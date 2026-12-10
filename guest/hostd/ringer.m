// SPDX-License-Identifier: GPL-3.0-or-later

// iOS's ring/silent switch, as iOS has it, for the app, which sets it from Android's ringer
// mode (Ringer.java: the switch is a HID event over the panel link, like the buttons). This
// module only reports: SpringBoard keeps the switch's position as the state of the
// notification "com.apple.springboard.ringerstate" (0 silent, otherwise ring), and the module
// writes it to kFile when it changes:
//   1 SILENT STATE
// SILENT 1 or 0, STATE as the notification has it. The app compares it with what it asked for.
//
// Not before kSettle seconds into the daemon's run: until SpringBoard has set it, the state is
// 0, which would read as silent.
#include "hostd.h"

#include <notify.h>
#include <stdio.h>

static const char kName[] = "ringer";
static const char kFile[] = "ringer";
static const char kNotification[] = "com.apple.springboard.ringerstate";
static const double kSettle = 30;

static void start(dispatch_queue_t queue) {
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kSettle * NSEC_PER_SEC)), queue, ^{
    int token = 0;
    uint32_t r = notify_register_check(kNotification, &token);
    if (r != NOTIFY_STATUS_OK) {
      idhost_log(kName, "notify_register_check(%s): %u", kNotification, r);
      return;
    }
    __block uint64_t last = UINT64_MAX;
    idhost_every(queue, 0.5, ^{
      uint64_t state = 0;
      if (notify_get_state(token, &state) != NOTIFY_STATUS_OK || state == last) return;
      char line[64];
      snprintf(line, sizeof line, "1 %d %llu\n", state == 0, (unsigned long long)state);
      if (!idhost_write(kFile, line)) return;
      idhost_log(kName, "%s (state %llu)", state == 0 ? "silent" : "ring", (unsigned long long)state);
      last = state;
    });
  });
}

IDHOST_MODULE_IN(ringer, start, "modes")
