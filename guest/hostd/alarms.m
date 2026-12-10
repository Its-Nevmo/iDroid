// SPDX-License-Identifier: GPL-3.0-or-later

// iOS's Clock alarms, for Android: every kPeriod seconds this module asks MobileTimer
// (MTAlarmManager, the Clock app's own client of mobiletimerd) for the alarms, and writes the
// enabled ones' next times to kFile, one per line, when they differ from what it wrote last:
//   1 <TAB> id <TAB> next fire, ms since 1970 <TAB> title
// The app (Alarms.java) sets an Android alarm clock for the earliest, which rings only when
// iOS is not running then: while it runs, iOS's own alarm rings.
#include "hostd.h"

#include <objc/runtime.h>

#include <string.h>

static const char kName[] = "alarms";
static const char kFile[] = "alarms";
static const double kPeriod = 30;

@interface NSObject (IDroidAlarms)
- (NSArray*)alarmsSync;
- (id)alarms;
- (id)resultWithTimeout:(double)timeout error:(id*)error;
- (BOOL)isEnabled;
- (NSDate*)nextFireDate;
- (NSString*)displayTitle;
- (NSString*)alarmIDString;
@end

static NSObject* g_manager;
static bool g_tried;
static NSString* g_last;

static NSObject* manager(void) {
  if (g_manager || g_tried) return g_manager;
  g_tried = true;
  if (!idhost_framework(kName, "MobileTimer")) return nil;
  Class cls = NSClassFromString(@"MTAlarmManager");
  if (!cls) {
    idhost_log(kName, "MobileTimer has no MTAlarmManager");
    return nil;
  }
  g_manager = [[cls alloc] init];
  return g_manager;
}

static NSArray* alarms(NSObject* m) {
  if ([m respondsToSelector:@selector(alarmsSync)]) return [m alarmsSync];
  if ([m respondsToSelector:@selector(alarms)]) {
    id future = [m alarms];
    if ([future respondsToSelector:@selector(resultWithTimeout:error:)]) {
      id error = nil;
      id result = [future resultWithTimeout:5 error:&error];
      if ([result isKindOfClass:[NSArray class]]) return result;
      if (error) idhost_log(kName, "alarms: %s", [[error description] UTF8String]);
    }
    return nil;
  }
  idhost_log(kName, "MTAlarmManager has neither alarmsSync nor alarms");
  g_manager = nil;  // and g_tried stays: not asked again
  return nil;
}

static NSString* clean(NSString* s) {
  if (![s isKindOfClass:[NSString class]]) return @"";
  s = [s stringByReplacingOccurrencesOfString:@"\t" withString:@" "];
  return [s stringByReplacingOccurrencesOfString:@"\n" withString:@" "];
}

static void look(void) {
  NSObject* m = manager();
  if (!m) return;
  NSArray* all = alarms(m);
  if (!all) return;
  NSMutableString* text = [NSMutableString string];
  for (NSObject* a in all) {
    if (![a respondsToSelector:@selector(nextFireDate)]) continue;
    if ([a respondsToSelector:@selector(isEnabled)] && ![a isEnabled]) continue;
    NSDate* next = [a nextFireDate];
    if (!next) continue;
    NSString* ident = [a respondsToSelector:@selector(alarmIDString)] ? [a alarmIDString] : @"";
    NSString* title = [a respondsToSelector:@selector(displayTitle)] ? [a displayTitle] : @"";
    [text appendFormat:@"1\t%@\t%lld\t%@\n", clean(ident), (long long)([next timeIntervalSince1970] * 1000), clean(title)];
  }
  if (g_last && [g_last isEqualToString:text]) return;
  if (idhost_write(kFile, text.UTF8String)) {
    g_last = [text copy];
    idhost_log(kName, "%lu alarms set", (unsigned long)[[text componentsSeparatedByString:@"\n"] count] - 1);
  }
}

static void start(dispatch_queue_t queue) {
  idhost_every(queue, kPeriod, ^{
    @autoreleasepool {
      look();
    }
  });
}

IDHOST_MODULE(alarms, start)
