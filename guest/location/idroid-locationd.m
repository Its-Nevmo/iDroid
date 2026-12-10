// SPDX-License-Identifier: GPL-3.0-or-later

// Android's location, as iOS's: hands the fixes the app gets from Android's LocationManager
// to locationd, which gives them to iOS's apps as the phone's own.
//
// The app (app/src/.../Location.java) writes the latest fix to kFix, one line of text,
// replaced whole (written beside it and renamed):
//   1 SEQ LATITUDE LONGITUDE ALTITUDE HACC VACC SPEED COURSE
// degrees, metres, metres a second and degrees from north; a negative accuracy, speed or
// course is unknown (an unknown altitude goes with a negative VACC). SEQ grows with each fix.
//
// There is no GPS behind the firmware's own path (AppleSPU and the sensor hub), so the fixes
// go in as simulated ones: CLSimulationManager, CoreLocation's private class that Xcode's
// Simulate Location reaches through the developer disk image's service. locationd takes it
// from a process with com.apple.locationd.simulation (entitlements.plist).
//
// locationd only runs for this daemon (tools/fwprep/launchd.go). Until the first fix, this
// daemon does not talk to it, so a phone without location permission for the app starts no
// locationd at all.
#import <CoreLocation/CoreLocation.h>
#import <Foundation/Foundation.h>
#include <objc/runtime.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>

static const char kFix[] = "/private/var/idroid/location";

// CoreLocation's private interface, looked up when used: a firmware that lacks any of it is
// said in the log, not a crash.
@interface NSObject (IDroidSimulation)
- (void)stopLocationSimulation;
- (void)clearSimulatedLocations;
- (void)appendSimulatedLocation:(CLLocation*)location;
- (void)flush;
- (void)startLocationSimulation;
@end

@interface CLLocationManager (IDroidPrivate)
+ (void)setLocationServicesEnabled:(BOOL)enabled;
@end

static NSObject* g_simulation;
static long long g_seq = -1;
static CLLocation* g_last;      // the fix locationd simulates now
static NSDate* g_last_at;

// A fix replaces the simulated one only when it has moved, or the one simulated has aged:
// every replacement stops and restarts locationd's simulation, which its clients see as the
// location going away and coming back, and Android gives a fix a second.
static const CLLocationDistance kMinMove = 25;  // metres
static const NSTimeInterval kMaxAge = 60;       // seconds

static NSObject* simulation(void) {
  if (g_simulation) return g_simulation;
  // A phone restored without Setup Assistant has Location Services off.
  if ([CLLocationManager respondsToSelector:@selector(setLocationServicesEnabled:)]) {
    if (![CLLocationManager locationServicesEnabled]) {
      [CLLocationManager setLocationServicesEnabled:YES];
      fprintf(stderr, "idroid-locationd: Location Services turned on\n");
    }
  } else {
    fprintf(stderr, "idroid-locationd: no +[CLLocationManager setLocationServicesEnabled:]\n");
  }
  Class cls = NSClassFromString(@"CLSimulationManager");
  SEL needed[] = {@selector(stopLocationSimulation), @selector(clearSimulatedLocations),
                  @selector(appendSimulatedLocation:), @selector(flush), @selector(startLocationSimulation)};
  if (!cls) {
    fprintf(stderr, "idroid-locationd: CoreLocation has no CLSimulationManager\n");
    return nil;
  }
  for (size_t i = 0; i < sizeof needed / sizeof *needed; ++i) {
    if (![cls instancesRespondToSelector:needed[i]]) {
      fprintf(stderr, "idroid-locationd: CLSimulationManager has no %s\n", sel_getName(needed[i]));
      return nil;
    }
  }
  g_simulation = [[cls alloc] init];
  return g_simulation;
}

// The fix in kFix if it is a new one: NO when there is none, it cannot be read, or it is the
// one delivered last.
static BOOL read_fix(long long* seq, double v[7]) {
  // The file is replaced whole for each fix: one unchanged since the last look is not read.
  static struct timespec seen;
  static off_t seen_size = -1;
  struct stat st;
  if (stat(kFix, &st) != 0) return NO;
  if (st.st_mtimespec.tv_sec == seen.tv_sec && st.st_mtimespec.tv_nsec == seen.tv_nsec && st.st_size == seen_size)
    return NO;
  seen = st.st_mtimespec;
  seen_size = st.st_size;
  FILE* f = fopen(kFix, "r");
  if (!f) return NO;
  int version = 0;
  int n = fscanf(f, "%d %lld %lf %lf %lf %lf %lf %lf %lf", &version, seq, &v[0], &v[1], &v[2], &v[3],
                 &v[4], &v[5], &v[6]);
  fclose(f);
  if (n != 9 || version != 1 || *seq == g_seq) return NO;
  if (!(v[0] >= -90 && v[0] <= 90 && v[1] >= -180 && v[1] <= 180)) return NO;
  return YES;
}

static void deliver(void) {
  long long seq;
  double v[7];
  if (!read_fix(&seq, v)) return;
  NSObject* sim = simulation();
  if (!sim) {
    g_seq = seq;  // said once in the log; the next fix tries again
    return;
  }
  CLLocationCoordinate2D where = CLLocationCoordinate2DMake(v[0], v[1]);
  if (g_last) {
    CLLocation* here = [[CLLocation alloc] initWithLatitude:v[0] longitude:v[1]];
    if ([here distanceFromLocation:g_last] < kMinMove && -[g_last_at timeIntervalSinceNow] < kMaxAge) {
      g_seq = seq;  // the same place: locationd keeps what it has
      return;
    }
  }
  CLLocation* fix = [[CLLocation alloc] initWithCoordinate:where
                                                  altitude:v[2]
                                        horizontalAccuracy:v[3] >= 0 ? v[3] : 65
                                          verticalAccuracy:v[4]
                                                    course:v[6]
                                                     speed:v[5]
                                                 timestamp:[NSDate date]];
  // As the developer tools do for each new place: the last one goes, this one comes.
  [sim stopLocationSimulation];
  [sim clearSimulatedLocations];
  [sim appendSimulatedLocation:fix];
  [sim flush];
  [sim startLocationSimulation];
  if (g_seq < 0) fprintf(stderr, "idroid-locationd: first fix delivered (seq %lld)\n", seq);
  g_seq = seq;
  g_last = fix;
  g_last_at = [NSDate date];
}

int main(void) {
  @autoreleasepool {
    fprintf(stderr, "idroid-locationd: watching %s\n", kFix);
    dispatch_queue_t q = dispatch_queue_create("dev.idroid.location", DISPATCH_QUEUE_SERIAL);
    // The app asks Android for a fix a second. A sleeping thread, not a dispatch timer
    // source: those never fired on the device (04fc150).
    [NSThread detachNewThreadWithBlock:^{
      fprintf(stderr, "idroid-locationd: polling\n");
      for (;;) {
        dispatch_sync(q, ^{
          @autoreleasepool {
            deliver();
          }
        });
        sleep(1);
      }
    }];
    dispatch_main();
  }
}
