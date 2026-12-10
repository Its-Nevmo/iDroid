// SPDX-License-Identifier: GPL-3.0-or-later

// Links from Android, opened in iOS: the app ("Open in iOS", OpenInIosActivity) writes kFile
//   1 SEQ URL
// (SEQ the time it was asked, in milliseconds since 1970) and this module opens URL as a tap
// on a link would, with LaunchServices' LSApplicationWorkspace: http and https in Safari,
// another scheme in the app that has it. One asked more than kStale seconds before the
// module saw it (iOS was not up yet) is opened all the same up to that age, then dropped.
#include "hostd.h"

#include <stdio.h>
#include <string.h>
#include <time.h>

static const char kName[] = "openurl";
static const char kFile[] = "openurl";
static const long long kStale = 300;

@interface NSObject (IDroidWorkspace)
+ (id)defaultWorkspace;
- (BOOL)openSensitiveURL:(NSURL*)url withOptions:(NSDictionary*)options;
- (BOOL)openURL:(NSURL*)url;
@end

static long long g_seq = -1;

static void open_url(const char* text) {
  int version = 0;
  long long seq = 0;
  char url[2048];
  if (sscanf(text, "%d %lld %2047s", &version, &seq, url) != 3 || version != 1 || seq == g_seq) return;
  g_seq = seq;
  if ((long long)time(NULL) - seq / 1000 > kStale) {
    idhost_log(kName, "dropped a link asked %lld s ago", (long long)time(NULL) - seq / 1000);
    return;
  }
  NSURL* u = [NSURL URLWithString:[NSString stringWithUTF8String:url]];
  if (!u) {
    idhost_log(kName, "not a URL: %s", url);
    return;
  }
  idhost_framework(kName, "MobileCoreServices");
  Class ws = NSClassFromString(@"LSApplicationWorkspace");
  NSObject* w = [ws respondsToSelector:@selector(defaultWorkspace)] ? [ws defaultWorkspace] : nil;
  BOOL ok = NO;
  const char* how = "no LSApplicationWorkspace";
  if ([w respondsToSelector:@selector(openSensitiveURL:withOptions:)]) {
    ok = [w openSensitiveURL:u withOptions:nil];
    how = "openSensitiveURL";
  }
  if (!ok && [w respondsToSelector:@selector(openURL:)]) {
    ok = [w openURL:u];
    how = "openURL";
  }
  idhost_log(kName, "%s %s: %s", how, url, ok ? "opened" : "refused");
}

static void start(dispatch_queue_t queue) {
  idhost_watch(queue, kFile, 0.5, ^(const char* text) {
    open_url(text);
  });
}

IDHOST_MODULE(openurl, start)
