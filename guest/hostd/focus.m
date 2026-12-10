// SPDX-License-Identifier: GPL-3.0-or-later

// iOS's Do Not Disturb follows Android's: the app (SystemModes.java) writes kFile when it shows
// and whenever Android's interruption filter changes:
//   1 on   or   1 off
// (on: anything but "all"), and this module turns iOS's Do Not Disturb Focus on or off to
// match, as Control Center's Focus button does: a user-requested mode assertion of
// DoNotDisturb's DNDModeAssertionService for the default mode, invalidated to turn it off.
//
// A setting that does not take is tried again every kRetry seconds, kTries times. Between
// changes on Android's side, iOS's own Focus is left as the user puts it.
#include "hostd.h"

#include <objc/runtime.h>
#include <stdio.h>
#include <string.h>

static const char kName[] = "focus";
static const char kFile[] = "dnd";
static const double kRetry = 2;
static const int kTries = 30;

@interface NSObject (IDroidDoNotDisturb)
+ (id)serviceForClientIdentifier:(NSString*)identifier;
+ (id)userRequestedAssertionDetailsWithIdentifier:(NSString*)identifier
                                   modeIdentifier:(NSString*)mode
                                         lifetime:(id)lifetime;
- (id)takeModeAssertionWithDetails:(id)details error:(id*)error;
- (BOOL)invalidateAllActiveModeAssertionsWithError:(id*)error;
- (id)activeModeAssertionWithError:(id*)error;
@end

static NSObject* g_service;
static Class g_details;
static bool g_tried;
static int g_want = -1;
static int g_left;

static NSObject* service(void) {
  if (g_service || g_tried) return g_service;
  g_tried = true;
  if (!idhost_framework(kName, "DoNotDisturb")) return nil;
  Class cls = NSClassFromString(@"DNDModeAssertionService");
  g_details = NSClassFromString(@"DNDModeAssertionDetails");
  if (!cls || !g_details || ![cls respondsToSelector:@selector(serviceForClientIdentifier:)] ||
      ![g_details respondsToSelector:@selector(userRequestedAssertionDetailsWithIdentifier:modeIdentifier:lifetime:)]) {
    idhost_log(kName, "DoNotDisturb lacks DNDModeAssertionService or DNDModeAssertionDetails as known");
    return nil;
  }
  g_service = [cls serviceForClientIdentifier:@"com.apple.donotdisturb.control-center.module"];
  SEL needed[] = {@selector(takeModeAssertionWithDetails:error:), @selector(invalidateAllActiveModeAssertionsWithError:),
                  @selector(activeModeAssertionWithError:)};
  for (size_t i = 0; g_service && i < sizeof needed / sizeof *needed; ++i) {
    if (![g_service respondsToSelector:needed[i]]) {
      idhost_log(kName, "DNDModeAssertionService has no %s", sel_getName(needed[i]));
      g_service = nil;
    }
  }
  return g_service;
}

static int active(NSObject* s) {
  id error = nil;
  return [s activeModeAssertionWithError:&error] != nil;
}

static void settle(void) {
  if (g_want < 0 || g_left <= 0) return;
  NSObject* s = service();
  if (!s) {
    g_left = 0;
    return;
  }
  int now = active(s);
  if (now == g_want) {
    g_left = 0;
    return;
  }
  id error = nil;
  if (g_want) {
    id details = [g_details userRequestedAssertionDetailsWithIdentifier:@"com.apple.control-center.manual-toggle"
                                                         modeIdentifier:@"com.apple.donotdisturb.mode.default"
                                                               lifetime:nil];
    [s takeModeAssertionWithDetails:details error:&error];
  } else {
    [s invalidateAllActiveModeAssertionsWithError:&error];
  }
  int after = active(s);
  idhost_log(kName, "%d -> %d: now %d%s%s", now, g_want, after, error ? ": " : "",
             error ? [[error description] UTF8String] : "");
  if (after == g_want) g_left = 0;
  else if (--g_left == 0) idhost_log(kName, "iOS keeps %d; giving up until Android changes", after);
}

static void start(dispatch_queue_t queue) {
  idhost_watch(queue, kFile, 1, ^(const char* text) {
    int version = 0;
    char word[8];
    if (sscanf(text, "%d %7s", &version, word) != 2 || version != 1) return;
    int want = !strcmp(word, "on") ? 1 : !strcmp(word, "off") ? 0 : -1;
    if (want < 0) return;
    g_want = want;
    g_left = kTries;
    settle();
  });
  idhost_every(queue, kRetry, ^{
    settle();
  });
}

IDHOST_MODULE_IN(focus, start, "modes")
