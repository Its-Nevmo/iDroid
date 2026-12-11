// SPDX-License-Identifier: GPL-3.0-or-later

// Mach semaphores: the answers of create, wait, signal and destroy, with nobody waiting.
#include <mach/mach.h>
#include <mach/semaphore.h>

#include "abi.h"

int main(void) {
  mach_port_t self = mach_task_self();
  const mach_timespec_t now = {0, 0};
  semaphore_t sem = MACH_PORT_NULL;
  REC("create value -1", "kr=%d", semaphore_create(self, &sem, SYNC_POLICY_FIFO, -1));
  // Which policies there are.
  static const int policies[] = {1, 2, 3, 4, 5, 6, 7, 8, 16, 99, -1};
  for (unsigned i = 0; i < sizeof policies / sizeof policies[0]; ++i) {
    char key[32];
    snprintf(key, sizeof key, "create policy %d", policies[i]);
    semaphore_t s = MACH_PORT_NULL;
    kern_return_t kr = semaphore_create(self, &s, policies[i], 0);
    REC(key, "kr=%d", kr);
    if (!kr) semaphore_destroy(self, s);
  }
  REC("create value 0", "kr=%d", semaphore_create(self, &sem, SYNC_POLICY_FIFO, 0));
  REC("timedwait at 0", "kr=%d", semaphore_timedwait(sem, now));
  REC("signal", "kr=%d", semaphore_signal(sem));
  REC("timedwait at 1", "kr=%d", semaphore_timedwait(sem, now));
  REC("signal_all, nobody waiting", "kr=%d", semaphore_signal_all(sem));
  REC("timedwait after signal_all", "kr=%d", semaphore_timedwait(sem, now));
  REC("signal a port that is no semaphore", "kr=%d", semaphore_signal(self));

  // (What a waiter is woken with, by signal_all and by destroy, is not recorded here: nothing
  // tells this program that a thread has reached its wait. tests/guest/semshare.c checks it.)
  REC("destroy", "kr=%d", semaphore_destroy(self, sem));
  REC("signal a destroyed one", "kr=%d", semaphore_signal(sem));
  REC("destroy again", "kr=%d", semaphore_destroy(self, sem));
  ABI_END();
  return 0;
}
