// SPDX-License-Identifier: GPL-3.0-or-later

// Prints the serialized form (IOHIDEventCreateData) of the firmware's own accelerometer, gyro
// and orientation events, to compare with what ikernel's motion services put in their queues
// (kernel/iokit.cpp: HidMotionEventData, HidOrientationEventData). Constructors the firmware
// lacks are reported, not linked against.
#include <CoreFoundation/CoreFoundation.h>
#include <dlfcn.h>
#include <stdio.h>

typedef struct __IOHIDEvent* IOHIDEventRef;
typedef IOHIDEventRef (*Xyz)(CFAllocatorRef, uint64_t, double, double, double, uint32_t);
typedef IOHIDEventRef (*Usage)(CFAllocatorRef, uint64_t, uint32_t, uint32_t);
typedef CFDataRef (*Data)(CFAllocatorRef, IOHIDEventRef);
typedef CFIndex (*GetInt)(IOHIDEventRef, uint32_t);

static Data create_data;

static void dump(const char* what, IOHIDEventRef e) {
  if (!e) {
    printf("%s: none\n", what);
    return;
  }
  CFDataRef d = create_data(NULL, e);
  const uint8_t* p = CFDataGetBytePtr(d);
  printf("%s (%ld):", what, CFDataGetLength(d));
  for (CFIndex i = 0; i < CFDataGetLength(d); ++i) printf("%s%02x", i % 4 ? "" : " ", p[i]);
  printf("\n");
}

static void* sym(void* h, const char* name) {
  void* p = dlsym(h, name);
  if (!p) printf("%s: not in the firmware\n", name);
  return p;
}

int main(void) {
  void* h = dlopen("/System/Library/Frameworks/IOKit.framework/IOKit", RTLD_NOW);
  if (!h) {
    printf("no IOKit\n");
    return 1;
  }
  create_data = (Data)sym(h, "IOHIDEventCreateData");
  if (!create_data) return 1;
  // Distinct values, so each field is found in the bytes: x 0.25, y -0.5, z 1.0.
  Xyz accel = (Xyz)sym(h, "IOHIDEventCreateAccelerometerEvent");
  Xyz gyro = (Xyz)sym(h, "IOHIDEventCreateGyroEvent");
  Xyz polar = (Xyz)sym(h, "IOHIDEventCreateOrientationEvent");
  Usage device = (Usage)sym(h, "IOHIDEventCreateDeviceOrientationEventWithUsage");
  GetInt get = (GetInt)sym(h, "IOHIDEventGetIntegerValue");
  if (accel) dump("accelerometer", accel(NULL, 1234, 0.25, -0.5, 1.0, 0));
  if (gyro) dump("gyro", gyro(NULL, 1234, 0.25, -0.5, 1.0, 0));
  if (polar) dump("orientation polar", polar(NULL, 1234, 0.25, -0.5, 1.0, 0));
  if (device) {
    IOHIDEventRef e = device(NULL, 1234, 0x67, 0);  // landscape left
    dump("orientation device usage 0x67", e);
    // kIOHIDEventFieldOrientation* are type 10 << 16 | index: the orientation type is one of them.
    if (e && get)
      for (uint32_t f = 0; f < 8; ++f) printf("  field 0xA%04x = %ld\n", f, get(e, 0xA0000 | f));
  }
  return 0;
}
