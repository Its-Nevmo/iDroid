// SPDX-License-Identifier: GPL-3.0-or-later

// A one-time look at how this firmware turns the device's orientation into the interface's:
// which functions, classes and methods of the frameworks on that path speak of orientation.
// It reads names only (the images' symbol tables and the Objective-C runtime), changes
// nothing, and writes what it finds to the daemon's log (hostd.log), lines "probe: ...".
//
// Once: it leaves kDone in kIDHostDir before it starts, so a framework that cannot be loaded
// here does not stop the daemon at every boot. Delete that file to look again. Off by the
// word "probe" in files/guest-off.
#include "hostd.h"

#include <dlfcn.h>
#include <mach-o/dyld.h>
#include <mach-o/loader.h>
#include <mach-o/nlist.h>
#include <objc/runtime.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static const char kName[] = "probe";
static const char kDone[] = "probe-done";
static const unsigned kSettle = 20;     // seconds after the daemon starts
static const unsigned kMaxLines = 600;  // in all

static const char* const kFrameworks[] = {
    "BackBoardServices", "BackBoardHIDEventFoundation", "CoreMotion", "FrontBoardServices",
    "FrontBoard", "SpringBoardServices", "BoardServices", "CoreLocation",
};

static unsigned g_lines;

static bool say(const char* format, ...) __attribute__((format(printf, 1, 2)));
static bool say(const char* format, ...) {
  if (g_lines >= kMaxLines) return false;
  ++g_lines;
  char line[512];
  va_list ap;
  va_start(ap, format);
  vsnprintf(line, sizeof line, format, ap);
  va_end(ap);
  idhost_log(kName, "%s", line);
  return true;
}

// Whether a name is about the device's orientation or its motion sensors.
static bool wanted(const char* s) {
  return strstr(s, "rientation") || strstr(s, "Accelerometer") || strstr(s, "accelerometer") ||
         strstr(s, "DeviceMotion");
}

// The loaded image whose path ends in "/NAME".
static const struct mach_header_64* image_named(const char* name, intptr_t* slide, const char** path) {
  char tail[128];
  snprintf(tail, sizeof tail, "/%s", name);
  const size_t n = strlen(tail);
  for (uint32_t i = 0; i < _dyld_image_count(); ++i) {
    const char* p = _dyld_get_image_name(i);
    const size_t len = p ? strlen(p) : 0;
    if (len >= n && !strcmp(p + len - n, tail)) {
      *slide = _dyld_get_image_vmaddr_slide(i);
      *path = p;
      return (const struct mach_header_64*)_dyld_get_image_header(i);
    }
  }
  return NULL;
}

// The image's defined external symbols that `wanted` takes.
static void symbols(const char* name, const struct mach_header_64* mh, intptr_t slide) {
  const struct load_command* lc = (const struct load_command*)(mh + 1);
  const struct symtab_command* st = NULL;
  const struct segment_command_64* linkedit = NULL;
  for (uint32_t i = 0; i < mh->ncmds; ++i) {
    if (lc->cmd == LC_SYMTAB) st = (const struct symtab_command*)lc;
    if (lc->cmd == LC_SEGMENT_64 && !strcmp(((const struct segment_command_64*)lc)->segname, "__LINKEDIT"))
      linkedit = (const struct segment_command_64*)lc;
    lc = (const struct load_command*)((const char*)lc + lc->cmdsize);
  }
  if (!st || !linkedit) {
    say("%s: no symbol table", name);
    return;
  }
  const uintptr_t base = (uintptr_t)slide + linkedit->vmaddr - linkedit->fileoff;
  const struct nlist_64* syms = (const struct nlist_64*)(base + st->symoff);
  const char* strs = (const char*)(base + st->stroff);
  unsigned found = 0;
  for (uint32_t i = 0; i < st->nsyms; ++i) {
    const struct nlist_64* s = &syms[i];
    if ((s->n_type & N_STAB) || (s->n_type & N_TYPE) != N_SECT || !(s->n_type & N_EXT)) continue;
    if (s->n_un.n_strx >= st->strsize) continue;
    const char* sym = strs + s->n_un.n_strx;
    if (!wanted(sym) || !strncmp(sym, "_OBJC_", 6)) continue;
    if (!say("%s: symbol %s", name, sym)) return;
    ++found;
  }
  say("%s: %u symbols of %u", name, found, st->nsyms);
}

static void methods(const char* name, Class cls, bool meta) {
  unsigned n = 0;
  Method* list = class_copyMethodList(meta ? object_getClass((id)cls) : cls, &n);
  for (unsigned i = 0; i < n; ++i) {
    const char* sel = sel_getName(method_getName(list[i]));
    if (wanted(sel) || wanted(class_getName(cls)))
      if (!say("%s: %c[%s %s]", name, meta ? '+' : '-', class_getName(cls), sel)) break;
  }
  free(list);
}

// The image's classes: every method of a class whose name `wanted` takes, and the methods
// `wanted` takes of the others.
static void classes(const char* name, const char* path) {
  unsigned n = 0;
  const char** names = objc_copyClassNamesForImage(path, &n);
  for (unsigned i = 0; i < n && g_lines < kMaxLines; ++i) {
    Class cls = objc_getClass(names[i]);
    if (!cls) continue;
    methods(name, cls, true);
    methods(name, cls, false);
  }
  free(names);
}

static void* probe_main(void* unused) {
  (void)unused;
  sleep(kSettle);
  for (size_t i = 0; i < sizeof kFrameworks / sizeof kFrameworks[0]; ++i) {
    const char* fw = kFrameworks[i];
    if (!idhost_framework(kName, fw)) continue;
    intptr_t slide = 0;
    const char* path = NULL;
    const struct mach_header_64* mh = image_named(fw, &slide, &path);
    if (!mh) {
      say("%s: loaded, but not among the images", fw);
      continue;
    }
    symbols(fw, mh, slide);
    classes(fw, path);
  }
  say("done (%u lines)", g_lines);
  return NULL;
}

static void start(dispatch_queue_t queue) {
  (void)queue;
  char buf[8];
  if (idhost_read(kDone, buf, sizeof buf)) return;
  if (!idhost_write(kDone, "1\n")) {
    idhost_log(kName, "cannot write %s: not looking", kDone);
    return;
  }
  pthread_t t;
  if (pthread_create(&t, NULL, probe_main, NULL) == 0) pthread_detach(t);
}

IDHOST_MODULE(probe, start)
