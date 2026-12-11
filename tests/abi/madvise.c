// SPDX-License-Identifier: GPL-3.0-or-later

// madvise(MADV_ZERO): which pages read as zeroes afterwards, and what it answers, and leaves
// alone, where a page cannot be written. WebKit's allocators ask whether the kernel knows this
// advice by giving it for a page they mapped PROT_NONE.
#include <errno.h>
#include <mach/mach.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>

#include "abi.h"

// The iOS SDK's mach_vm.h declares nothing.
extern kern_return_t mach_vm_copy(vm_map_t task, uint64_t source, uint64_t size, uint64_t dest);
extern kern_return_t mach_vm_remap(vm_map_t task, uint64_t* target, uint64_t size, uint64_t mask, int flags,
                                   vm_map_t source_task, uint64_t source, boolean_t copy, vm_prot_t* cur,
                                   vm_prot_t* max, vm_inherit_t inheritance);

static size_t page;

static char* map(size_t pages, int flags) {
  return mmap(NULL, pages * page, PROT_READ | PROT_WRITE, MAP_ANON | flags, -1, 0);
}

// Pages with something in them whose first byte is a zero: one byte does not say that a page
// is clear.
static void fill(char* m, size_t pages) {
  for (size_t i = 0; i < pages; ++i) {
    memset(m + i * page, 5, page);
    m[i * page] = 0;
  }
}

// What is in each page: 0 all zeroes, 5 what fill() put there, ? neither; - not readable.
static const char* look(const char* m, size_t pages, const char* unreadable) {
  static char s[16];
  for (size_t i = 0; i < pages; ++i) {
    size_t fives = 0, zeroes = 0;
    if (unreadable && unreadable[i] == '-') {
      s[i] = '-';
      continue;
    }
    for (size_t k = 0; k < page; ++k) {
      fives += m[i * page + k] == 5;
      zeroes += m[i * page + k] == 0;
    }
    s[i] = zeroes == page ? '0' : fives == page - 1 ? '5' : '?';
  }
  s[pages] = 0;
  return s;
}

#define ZERO(key, addr, len, m, pages, unreadable)                                   \
  do {                                                                               \
    errno = 0;                                                                       \
    int r_ = madvise(addr, len, MADV_ZERO);                                          \
    int e_ = r_ ? errno : 0;                                                         \
    REC(key, "r=%d errno=%d pages %s", r_, e_, look(m, pages, unreadable));          \
  } while (0)

int main(void) {
  page = (size_t)getpagesize();

  // Memory that can be written.
  char* m = map(4, MAP_PRIVATE);
  ZERO("never touched", m, 4 * page, m, 4, NULL);
  fill(m, 4);
  ZERO("two pages of four", m + page, 2 * page, m, 4, NULL);
  fill(m, 4);
  ZERO("no length", m, 0, m, 4, NULL);
  ZERO("a hundred bytes", m, 100, m, 4, NULL);
  fill(m, 4);
  ZERO("a page from a hundred bytes in", m + 100, page, m, 4, NULL);
  fill(m, 4);
  ZERO("a page from 4096 bytes in", m + 4096, page, m, 4, NULL);
  m[3 * page + 1] = 1;
  REC("a byte written after", "%d", m[3 * page + 1]);

  // A page that cannot be: what WebKit asks first.
  char* none = map(1, MAP_PRIVATE);
  mprotect(none, page, PROT_NONE);
  errno = 0;
  int r = madvise(none, page, MADV_ZERO);
  REC("no access, never touched", "r=%d errno=%d", r, r ? errno : 0);
  fill(m, 4);
  mprotect(m, 4 * page, PROT_NONE);
  errno = 0;
  r = madvise(m, 4 * page, MADV_ZERO);
  int e = r ? errno : 0;
  mprotect(m, 4 * page, PROT_READ | PROT_WRITE);
  REC("no access", "r=%d errno=%d pages %s", r, e, look(m, 4, NULL));
  fill(m, 4);
  mprotect(m, 4 * page, PROT_READ);
  ZERO("read only", m, 4 * page, m, 4, NULL);
  mprotect(m, 4 * page, PROT_WRITE);
  errno = 0;
  r = madvise(m, 4 * page, MADV_ZERO);
  e = r ? errno : 0;
  mprotect(m, 4 * page, PROT_READ | PROT_WRITE);
  REC("write only", "r=%d errno=%d pages %s", r, e, look(m, 4, NULL));

  // One such page among others.
  fill(m, 4);
  mprotect(m + 2 * page, page, PROT_READ);
  ZERO("the third of four read only", m, 4 * page, m, 4, NULL);
  mprotect(m + 2 * page, page, PROT_NONE);
  fill(m, 2);
  ZERO("the third of four no access", m, 4 * page, m, 4, "  - ");
  munmap(m + 2 * page, page);
  fill(m, 2);
  ZERO("the third of four unmapped", m, 4 * page, m, 4, "  - ");
  fill(m, 1);
  mprotect(m, page, PROT_READ);
  fill(m + page, 1);
  ZERO("the first of two read only", m, 2 * page, m, 2, NULL);
  errno = 0;
  r = madvise(m + 2 * page, page, MADV_ZERO);
  REC("unmapped", "r=%d errno=%d", r, r ? errno : 0);

  // Memory others see as well: shared, and mapped a second time.
  char* s = map(4, MAP_SHARED);
  fill(s, 4);
  ZERO("shared", s, 3 * page, s, 4, NULL);
  char* w = map(4, MAP_PRIVATE);
  fill(w, 4);
  uint64_t twice = 0;
  vm_prot_t cur, max;
  kern_return_t kr = mach_vm_remap(mach_task_self(), &twice, 4 * page, 0, VM_FLAGS_ANYWHERE, mach_task_self(),
                                   (uint64_t)w, FALSE, &cur, &max, VM_INHERIT_DEFAULT);
  ZERO("mapped twice", w, 3 * page, w, 4, NULL);
  REC("mapped twice, the other mapping", "kr=%d pages %s", kr, kr ? "" : look((char*)twice, 4, NULL));

  // More than one request's worth of pages, the last but one not writable.
  enum { kMany = 600 };
  char* b = map(kMany, MAP_PRIVATE);
  fill(b, kMany);
  mprotect(b + (kMany - 2) * page, page, PROT_READ);
  errno = 0;
  r = madvise(b, kMany * page, MADV_ZERO);
  e = r ? errno : 0;
  size_t clear = 0;
  while (clear < kMany && look(b + clear * page, 1, NULL)[0] == '0') ++clear;
  REC("600 pages, the last but one read only", "r=%d errno=%d zeroed %zu", r, e, clear);

  // A copy of memory, which the kernel may refuse to zero. If it does not, it is zeroes.
  enum { kCopy = 64 };
  char* from = map(kCopy, MAP_PRIVATE);
  char* to = map(kCopy, MAP_PRIVATE);
  fill(from, kCopy);
  kr = mach_vm_copy(mach_task_self(), (uint64_t)from, kCopy * page, (uint64_t)to);
  r = madvise(to, kCopy * page, MADV_ZERO);
  clear = 0;
  while (clear < kCopy && look(to + clear * page, 1, NULL)[0] == '0') ++clear;
  REC("a copy, zeroed or refused", "kr=%d %s", kr, r || clear == kCopy ? "yes" : "no");
  clear = 0;
  while (clear < kCopy && look(from + clear * page, 1, NULL)[0] == '5') ++clear;
  REC("a copy, what it was made of", "pages left %zu", clear);
  ABI_END();
  return 0;
}
