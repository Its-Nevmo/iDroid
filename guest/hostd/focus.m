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
static char g_text[64];  // the app's line being applied (idhost_applied once it holds)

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

static NSString* const kDefaultMode = @"com.apple.donotdisturb.mode.default";

// The active mode assertion's mode, or nil if none; *failed when it could not be read.
static NSString* active_mode(NSObject* s, bool* failed) {
  id error = nil;
  id assertion = [s activeModeAssertionWithError:&error];
  *failed = assertion == nil && error != nil;
  if (*failed) {
    idhost_log(kName, "cannot read the active Focus: %s", [[error description] UTF8String]);
    return nil;
  }
  if (!assertion) return nil;
  id mode = nil;
  @try {
    mode = [assertion valueForKeyPath:@"details.modeIdentifier"];
  } @catch (NSException* e) {
    mode = nil;
  }
  return [mode isKindOfClass:[NSString class]] ? mode : @"";  // "": a Focus whose mode is not known
}

// 1: Do Not Disturb is the active Focus; 0: it is not (none, or another Focus such as Work);
// -1: not known (the query failed).
static int active(NSObject* s) {
  bool failed;
  NSString* mode = active_mode(s, &failed);
  if (failed) return -1;
  return [mode isEqualToString:kDefaultMode];
}

static void settle(void) {
  if (g_want < 0 || g_left <= 0) return;
  NSObject* s = service();
  if (!s) {
    g_left = 0;
    return;
  }
  int now = active(s);
  if (now < 0) {  // not known: try again later, a try less
    if (--g_left == 0) idhost_log(kName, "Focus state cannot be read; giving up until Android changes");
    return;
  }
  if (now == g_want) {
    g_left = 0;
    idhost_applied(kFile, g_text);
    return;
  }
  id error = nil;
  if (g_want) {
    // Another Focus (Work, Sleep) the user chose stays theirs: Android's Do Not Disturb
    // does not replace it.
    bool failed;
    NSString* mode = active_mode(s, &failed);
    if (mode && ![mode isEqualToString:kDefaultMode]) {
      idhost_log(kName, "another Focus (%s) is on; left as it is", mode.UTF8String);
      g_left = 0;
      idhost_applied(kFile, g_text);
      return;
    }
    id details = [g_details userRequestedAssertionDetailsWithIdentifier:@"com.apple.control-center.manual-toggle"
                                                         modeIdentifier:kDefaultMode
                                                               lifetime:nil];
    [s takeModeAssertionWithDetails:details error:&error];
  } else {
    // Only Do Not Disturb is turned off (active() said it is the one on): another Focus
    // the user chose is left alone.
    [s invalidateAllActiveModeAssertionsWithError:&error];
  }
  int after = active(s);
  idhost_log(kName, "%d -> %d: now %d%s%s", now, g_want, after, error ? ": " : "",
             error ? [[error description] UTF8String] : "");
  if (after == g_want) {
    g_left = 0;
    idhost_applied(kFile, g_text);
  }
  else if (--g_left == 0) idhost_log(kName, "iOS keeps %d; giving up until Android changes", after);
}

static void start(dispatch_queue_t queue) {
  idhost_watch(queue, kFile, 1, ^(const char* text) {
    int version = 0;
    char word[8];
    if (sscanf(text, "%d %7s", &version, word) != 2 || version != 1) return;
    int want = !strcmp(word, "on") ? 1 : !strcmp(word, "off") ? 0 : -1;
    if (want < 0 || !idhost_is_new(kFile, text)) return;
    snprintf(g_text, sizeof g_text, "%s", text);
    g_want = want;
    g_left = kTries;
    settle();
  });
  idhost_every(queue, kRetry, ^{
    settle();
  });
}

IDHOST_MODULE(focus, start)
