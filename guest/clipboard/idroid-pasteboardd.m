// SPDX-License-Identifier: GPL-3.0-or-later

// Android's clipboard, as iOS's, both ways: text copied in Android can be pasted in iOS, and
// text copied in iOS can be pasted in Android.
//
// Two files in kDir, each replaced whole (written beside it and renamed):
//   to-ios    written by the app (app/src/.../ClipLink.java), read here;
//   from-ios  written here, read by the app.
// Each is a first line "1 SEQ", then the text, UTF-8, to the end of the file. SEQ grows with
// each new text from that side.
//
// Here, the general pasteboard is asked for its change count once a second, from half a
// minute after the daemon starts (a process without a UI gets no change notifications):
// when it changes and holds text that did not come from Android, the text goes to from-ios. A new to-ios becomes the pasteboard's string.
// Neither side sends back the text it was just given, so nothing loops.
//
// Reading the pasteboard of another app is what iOS asks the user about ("Allow Paste"); a
// daemon has no UI to ask in. entitlements.plist names what is believed to let a system
// process read without asking; if reads come back empty, the log says so once and only
// Android-to-iOS works.
#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>

static NSString* const kDir = @"/private/var/idroid/clipboard";
static const size_t kMaxText = 1 << 20;  // a megabyte of text; more is not sent either way
static const int kStartDelay = 30;       // seconds after the daemon starts

static long long g_in_seq = -1;   // the last to-ios taken
static long long g_out_seq;       // the last from-ios written
static NSInteger g_count = -1;    // the pasteboard's change count last seen
static NSString* g_last;          // the text last moved, either way
static BOOL g_said_denied;

static NSString* path(NSString* name) {
  return [kDir stringByAppendingPathComponent:name];
}

// The text of a file as above: nil where there is none, it cannot be read, or its SEQ is seq.
static NSString* read_text(NSString* name, long long* seq) {
  NSData* data = [NSData dataWithContentsOfFile:path(name)];
  if (!data || data.length > kMaxText + 64) return nil;
  const char* bytes = data.bytes;
  const char* nl = memchr(bytes, '\n', data.length);
  if (!nl) return nil;
  int version = 0;
  long long s = -1;
  NSString* head = [[NSString alloc] initWithBytes:bytes length:(NSUInteger)(nl - bytes) encoding:NSASCIIStringEncoding];
  if (!head || sscanf(head.UTF8String, "%d %lld", &version, &s) != 2 || version != 1 || s == *seq) return nil;
  *seq = s;
  NSUInteger off = (NSUInteger)(nl + 1 - bytes);
  return [[NSString alloc] initWithBytes:bytes + off length:data.length - off encoding:NSUTF8StringEncoding];
}

static void write_text(NSString* name, long long seq, NSString* text) {
  NSMutableData* data = [[NSString stringWithFormat:@"1 %lld\n", seq] dataUsingEncoding:NSASCIIStringEncoding].mutableCopy;
  [data appendData:[text dataUsingEncoding:NSUTF8StringEncoding]];
  NSString* fresh = [path(name) stringByAppendingString:@".new"];
  if (![data writeToFile:fresh atomically:NO] || rename(fresh.fileSystemRepresentation, path(name).fileSystemRepresentation) != 0) {
    fprintf(stderr, "idroid-pasteboardd: cannot write %s\n", path(name).UTF8String);
    return;
  }
  chmod(path(name).fileSystemRepresentation, 0666);
}

// Whether to-ios was replaced since the last look (the app replaces it whole for each text):
// one that was not is not read again, up to a megabyte each second.
static BOOL to_ios_changed(void) {
  static struct timespec seen;
  static off_t seen_size = -1;
  struct stat st;
  if (stat(path(@"to-ios").fileSystemRepresentation, &st) != 0) return NO;
  if (st.st_mtimespec.tv_sec == seen.tv_sec && st.st_mtimespec.tv_nsec == seen.tv_nsec && st.st_size == seen_size)
    return NO;
  seen = st.st_mtimespec;
  seen_size = st.st_size;
  return YES;
}

static void step(void) {
  UIPasteboard* board = UIPasteboard.generalPasteboard;
  // Android to iOS.
  NSString* in = to_ios_changed() ? read_text(@"to-ios", &g_in_seq) : nil;
  if (in && ![in isEqualToString:g_last]) {
    board.string = in;
    g_last = in;
    g_count = board.changeCount;  // this change is ours: not sent back
    return;
  }
  // iOS to Android.
  NSInteger count = board.changeCount;
  if (count == g_count) return;
  BOOL first = g_count < 0;
  g_count = count;
  if (first || !board.hasStrings) return;  // what was there before this daemon started stays there
  NSString* text = board.string;
  if (!text) {
    if (!g_said_denied) fprintf(stderr, "idroid-pasteboardd: the pasteboard has text but gives none: iOS to Android is off\n");
    g_said_denied = YES;
    return;
  }
  if ([text isEqualToString:g_last] || strlen(text.UTF8String) > kMaxText) return;
  g_last = text;
  g_out_seq = MAX(g_out_seq + 1, (long long)([NSDate date].timeIntervalSince1970 * 1000));
  write_text(@"from-ios", g_out_seq, text);
}

int main(void) {
  @autoreleasepool {
    mkdir(kDir.fileSystemRepresentation, 0777);
    chmod(kDir.fileSystemRepresentation, 0777);
    // A to-ios from before this start is not pasted over what iOS has now.
    read_text(@"to-ios", &g_in_seq);
    fprintf(stderr, "idroid-pasteboardd: watching %s\n", kDir.UTF8String);
    dispatch_queue_t q = dispatch_get_main_queue();
    dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, q);
    // Not during the boot itself (the pasteboard server starts for this daemon's first ask,
    // and a first boot runs on the CPU): from kStartDelay on, once a second.
    dispatch_source_set_timer(timer, dispatch_time(DISPATCH_TIME_NOW, kStartDelay * (int64_t)NSEC_PER_SEC),
                              NSEC_PER_SEC, NSEC_PER_SEC / 4);
    dispatch_source_set_event_handler(timer, ^{
      @autoreleasepool {
        step();
      }
    });
    dispatch_resume(timer);
    dispatch_main();
  }
}
