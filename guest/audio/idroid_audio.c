// SPDX-License-Identifier: GPL-3.0-or-later

// The phone's speaker, as the iOS audio server sees it: a CoreAudio server plug-in (the
// public AudioServerPlugIn interface) that audiomxd's HAL loads from
// /Library/Audio/Plug-Ins/HAL beside the firmware's own drivers. On a phone the built-in
// devices come from BuiltinAudioPlugin, over the kernel's IOAudio2 family; here there is no
// such hardware, and this driver stands for it: an output device (the speaker) and an input
// device (the microphone), each 48 kHz stereo, 16-bit; and the haptic actuator, an output
// device of the same format named "Haptics", which is never a default.
//
// What the HAL mixes for the speaker is written, as it comes, to /dev/idroid-audio, which
// ikernel has in devfs and passes on to the host (kernel/hostlink.h): first what the
// samples are, then one write per IO cycle. What the microphone hears is read from
// /dev/idroid-mic, which the host fills while this driver has said (a one-byte record, 1 or
// 0) that the server takes input. What the server plays to the haptic actuator is reduced to
// its strength, one IO cycle at a time, and written to /dev/idroid-haptic as records the host
// turns into its vibrator's (kernel/hostlink.h); whether the server plays haptics through a
// device like this one is what its log on a device tells. The clock is the host's time;
// nothing paces the devices but that.
#include <CoreAudio/AudioServerPlugIn.h>
#include <CoreFoundation/CFPlugInCOM.h>
#include <CoreFoundation/CoreFoundation.h>
#include <fcntl.h>
#include <mach/mach_time.h>
#include <os/log.h>
#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <string.h>
#include <unistd.h>

enum {
  kObjPlugIn = kAudioObjectPlugInObject,
  kObjDevice = 2,
  kObjStream = 3,
  kObjMic = 4,
  kObjMicStream = 5,
  kObjHaptic = 6,
  kObjHapticStream = 7,
};

#define kDeviceUID CFSTR("Speaker")
#define kMicUID CFSTR("Microphone")
#define kHapticUID CFSTR("Haptics")
#define kSampleRate 48000.0
#define kChannels 2
#define kBytesPerFrame (kChannels * 2)
// The device's clock: a time stamp every kPeriodFrames, counted from when IO started.
#define kPeriodFrames 4800

static os_log_t gLog;
static AudioServerPlugInHostRef gHost;
static pthread_mutex_t gLock = PTHREAD_MUTEX_INITIALIZER;
static UInt32 gRefCount;
// Each device's IO: [0] the speaker, [1] the microphone, [2] the haptic actuator. Guarded by
// gLock.
static struct {
  UInt32 clients;
  UInt64 anchor;   // host time of sample 0
  UInt64 periods;  // time stamps given so far
} gIO[3];
static Float64 gHostTicksPerFrame;
static int gSpeaker = -1;          // /dev/idroid-audio
static int gMic = -1;              // /dev/idroid-mic
static int gHaptic = -1;           // /dev/idroid-haptic
static bool gHapticOn;             // the last record said a strength (IO thread only)

// What the host's microphone sent and the server has not read yet: a ring of frames,
// guarded by gMicLock. Kept short (kMicKeep at most) so that input is not late; after it
// ran dry, it gives silence until kMicPrime frames are there again.
#define kMicRingFrames 9600  // 200 ms
#define kMicKeep 4800        // 100 ms
#define kMicTrim 1920        // what a ring over kMicKeep is cut back to: 40 ms
#define kMicPrime 960        // 20 ms
#define kMicRecordBytes 1920 // the host's records: 10 ms (kernel/hostlink.h)
static pthread_mutex_t gMicLock = PTHREAD_MUTEX_INITIALIZER;
static UInt8 gMicRing[kMicRingFrames * 4];
static UInt32 gMicHead, gMicCount;  // first frame, frames held
static bool gMicPrimed;

// Whether there is a haptic actuator: not where the app's switch has put
// /private/var/idroid/haptics-off (its files/guest-off says "haptics"). Set once, as the
// driver starts; without it the haptic objects are none of the driver's.
static bool gHaptics;
static int device_index(AudioObjectID device) { return device == kObjMic ? 1 : device == kObjHaptic ? 2 : 0; }
static bool is_device(AudioObjectID o) { return o == kObjDevice || o == kObjMic || (o == kObjHaptic && gHaptics); }
static const char* const kDeviceNames[3] = {"speaker", "microphone", "haptics"};

static const AudioStreamBasicDescription kFormat = {
    .mSampleRate = kSampleRate,
    .mFormatID = kAudioFormatLinearPCM,
    .mFormatFlags = kAudioFormatFlagIsSignedInteger | kAudioFormatFlagsNativeEndian | kAudioFormatFlagIsPacked,
    .mBytesPerPacket = kBytesPerFrame,
    .mFramesPerPacket = 1,
    .mBytesPerFrame = kBytesPerFrame,
    .mChannelsPerFrame = kChannels,
    .mBitsPerChannel = 16,
};

static const char* fourcc(UInt32 v, char out[5]) {
  for (int i = 0; i < 4; ++i) {
    char c = (char)(v >> (24 - 8 * i));
    out[i] = (c >= 32 && c < 127) ? c : '.';
  }
  out[4] = 0;
  return out;
}

// ---- properties ----

// One value of a fixed size.
#define PUT(type, value)                                                \
  do {                                                                  \
    *outSize = sizeof(type);                                            \
    if (out) {                                                          \
      if (inSize < sizeof(type)) return kAudioHardwareBadPropertySizeError; \
      *(type*)out = (value);                                            \
    }                                                                   \
    return kAudioHardwareNoError;                                       \
  } while (0)

// An array: all of it is the size; as many items as fit are given.
static OSStatus put_array(const void* items, UInt32 count, UInt32 item_size, UInt32 inSize, UInt32* outSize, void* out) {
  if (!out) {
    *outSize = count * item_size;
    return kAudioHardwareNoError;
  }
  UInt32 n = inSize / item_size;
  if (n > count) n = count;
  memcpy(out, items, (size_t)n * item_size);
  *outSize = n * item_size;
  return kAudioHardwareNoError;
}

// The value of a property, or with out == NULL its size; kAudioHardwareUnknownPropertyError
// for what the object does not have.
static OSStatus property(AudioObjectID object, const AudioObjectPropertyAddress* a, UInt32 qualifierSize,
                         const void* qualifier, UInt32 inSize, UInt32* outSize, void* out) {
  const bool output_side = a->mScope == kAudioObjectPropertyScopeGlobal || a->mScope == kAudioObjectPropertyScopeOutput;
  const bool input_side = a->mScope == kAudioObjectPropertyScopeGlobal || a->mScope == kAudioObjectPropertyScopeInput;
  static const AudioObjectID kDevices[3] = {kObjDevice, kObjMic, kObjHaptic};
  const bool mic = object == kObjMic || object == kObjMicStream;
  const bool haptic = object == kObjHaptic || object == kObjHapticStream;
  if (haptic && !gHaptics) return kAudioHardwareBadObjectError;
  const AudioObjectID kDevice[1] = {mic ? kObjMic : haptic ? kObjHaptic : kObjDevice};
  const AudioObjectID kStream[1] = {mic ? kObjMicStream : haptic ? kObjHapticStream : kObjStream};
  const bool this_side = mic ? input_side : output_side;
  switch (object) {
    case kObjPlugIn:
      switch (a->mSelector) {
        case kAudioObjectPropertyBaseClass: PUT(AudioClassID, kAudioObjectClassID);
        case kAudioObjectPropertyClass: PUT(AudioClassID, kAudioPlugInClassID);
        case kAudioObjectPropertyOwner: PUT(AudioObjectID, kAudioObjectUnknown);
        case kAudioObjectPropertyManufacturer: PUT(CFStringRef, CFSTR("iDroid"));
        case kAudioObjectPropertyOwnedObjects:
        case kAudioPlugInPropertyDeviceList: return put_array(kDevices, gHaptics ? 3 : 2, sizeof(AudioObjectID), inSize, outSize, out);
        case kAudioPlugInPropertyBoxList: return put_array(kDevices, 0, sizeof(AudioObjectID), inSize, outSize, out);
        case kAudioPlugInPropertyTranslateUIDToBox: PUT(AudioObjectID, kAudioObjectUnknown);
        case kAudioPlugInPropertyTranslateUIDToDevice: {
          CFStringRef uid = qualifierSize == sizeof(CFStringRef) && qualifier ? *(CFStringRef*)qualifier : NULL;
          PUT(AudioObjectID, !uid                         ? kAudioObjectUnknown
                             : CFEqual(uid, kDeviceUID) ? kObjDevice
                             : CFEqual(uid, kMicUID)    ? kObjMic
                             : CFEqual(uid, kHapticUID) && gHaptics ? kObjHaptic
                                                        : kAudioObjectUnknown);
        }
        case kAudioPlugInPropertyResourceBundle: PUT(CFStringRef, CFSTR(""));
      }
      break;
    case kObjDevice:
    case kObjMic:
    case kObjHaptic:
      switch (a->mSelector) {
        case kAudioObjectPropertyBaseClass: PUT(AudioClassID, kAudioObjectClassID);
        case kAudioObjectPropertyClass: PUT(AudioClassID, kAudioDeviceClassID);
        case kAudioObjectPropertyOwner: PUT(AudioObjectID, kObjPlugIn);
        case kAudioObjectPropertyName: PUT(CFStringRef, mic ? CFSTR("Microphone") : haptic ? CFSTR("Haptics") : CFSTR("Speaker"));
        case kAudioObjectPropertyManufacturer: PUT(CFStringRef, CFSTR("iDroid"));
        case kAudioDevicePropertyDeviceUID: PUT(CFStringRef, mic ? kMicUID : haptic ? kHapticUID : kDeviceUID);
        case kAudioDevicePropertyModelUID: PUT(CFStringRef, CFSTR("iDroidAudio"));
        case kAudioDevicePropertyTransportType: PUT(UInt32, kAudioDeviceTransportTypeBuiltIn);
        case kAudioDevicePropertyRelatedDevices: return put_array(kDevice, 1, sizeof(AudioObjectID), inSize, outSize, out);
        case kAudioDevicePropertyClockDomain: PUT(UInt32, 0);
        case kAudioDevicePropertyDeviceIsAlive: PUT(UInt32, 1);
        case kAudioDevicePropertyDeviceIsRunning: {
          pthread_mutex_lock(&gLock);
          UInt32 running = gIO[device_index(object)].clients > 0;
          pthread_mutex_unlock(&gLock);
          PUT(UInt32, running);
        }
        case kAudioDevicePropertyDeviceCanBeDefaultDevice:
        case kAudioDevicePropertyDeviceCanBeDefaultSystemDevice: PUT(UInt32, this_side && !haptic);  // never the haptics
        case kAudioDevicePropertyLatency:
        case kAudioDevicePropertySafetyOffset: PUT(UInt32, 0);
        case kAudioObjectPropertyOwnedObjects:
        case kAudioDevicePropertyStreams: return put_array(kStream, this_side, sizeof(AudioObjectID), inSize, outSize, out);
        case kAudioObjectPropertyControlList: return put_array(kStream, 0, sizeof(AudioObjectID), inSize, outSize, out);
        case kAudioDevicePropertyNominalSampleRate: PUT(Float64, kSampleRate);
        case kAudioDevicePropertyAvailableNominalSampleRates: {
          static const AudioValueRange kRates[1] = {{kSampleRate, kSampleRate}};
          return put_array(kRates, 1, sizeof(AudioValueRange), inSize, outSize, out);
        }
        case kAudioDevicePropertyIsHidden: PUT(UInt32, 0);
        case kAudioDevicePropertyZeroTimeStampPeriod: PUT(UInt32, kPeriodFrames);
        case kAudioDevicePropertyPreferredChannelsForStereo: {
          static const UInt32 kLeftRight[2] = {1, 2};
          *outSize = sizeof kLeftRight;
          if (out) {
            if (inSize < sizeof kLeftRight) return kAudioHardwareBadPropertySizeError;
            memcpy(out, kLeftRight, sizeof kLeftRight);
          }
          return kAudioHardwareNoError;
        }
        case kAudioDevicePropertyPreferredChannelLayout: {
          const UInt32 size = offsetof(AudioChannelLayout, mChannelDescriptions) + kChannels * sizeof(AudioChannelDescription);
          *outSize = size;
          if (out) {
            if (inSize < size) return kAudioHardwareBadPropertySizeError;
            AudioChannelLayout* layout = out;
            memset(layout, 0, size);
            layout->mChannelLayoutTag = kAudioChannelLayoutTag_UseChannelDescriptions;
            layout->mNumberChannelDescriptions = kChannels;
            layout->mChannelDescriptions[0].mChannelLabel = kAudioChannelLabel_Left;
            layout->mChannelDescriptions[1].mChannelLabel = kAudioChannelLabel_Right;
          }
          return kAudioHardwareNoError;
        }
      }
      break;
    case kObjStream:
    case kObjMicStream:
    case kObjHapticStream:
      switch (a->mSelector) {
        case kAudioObjectPropertyBaseClass: PUT(AudioClassID, kAudioObjectClassID);
        case kAudioObjectPropertyClass: PUT(AudioClassID, kAudioStreamClassID);
        case kAudioObjectPropertyOwner: PUT(AudioObjectID, kDevice[0]);
        case kAudioObjectPropertyOwnedObjects: return put_array(kStream, 0, sizeof(AudioObjectID), inSize, outSize, out);
        case kAudioStreamPropertyIsActive: PUT(UInt32, 1);
        case kAudioStreamPropertyDirection: PUT(UInt32, mic ? 1 : 0);  // 1: input
        case kAudioStreamPropertyTerminalType:
          PUT(UInt32, mic ? kAudioStreamTerminalTypeMicrophone : kAudioStreamTerminalTypeSpeaker);
        case kAudioStreamPropertyStartingChannel: PUT(UInt32, 1);
        case kAudioStreamPropertyLatency: PUT(UInt32, 0);
        case kAudioStreamPropertyVirtualFormat:
        case kAudioStreamPropertyPhysicalFormat: PUT(AudioStreamBasicDescription, kFormat);
        case kAudioStreamPropertyAvailableVirtualFormats:
        case kAudioStreamPropertyAvailablePhysicalFormats: {
          static const AudioStreamRangedDescription kFormats[1] = {{kFormat, {kSampleRate, kSampleRate}}};
          return put_array(kFormats, 1, sizeof(AudioStreamRangedDescription), inSize, outSize, out);
        }
      }
      break;
    default:
      return kAudioHardwareBadObjectError;
  }
  return kAudioHardwareUnknownPropertyError;
}

static bool settable(AudioObjectID object, AudioObjectPropertySelector selector) {
  if (is_device(object)) return selector == kAudioDevicePropertyNominalSampleRate;
  if (object == kObjStream || object == kObjMicStream || object == kObjHapticStream)
    return selector == kAudioStreamPropertyIsActive || selector == kAudioStreamPropertyVirtualFormat ||
           selector == kAudioStreamPropertyPhysicalFormat;
  return false;
}

// What the server asks for and the device does not have, once each: how to learn what the
// layers above (Virtual Audio) expect of a built-in device.
static void note_unknown(AudioObjectID object, const AudioObjectPropertyAddress* a) {
  static UInt32 seen[64][2];
  static int count;
  pthread_mutex_lock(&gLock);
  bool is_new = count < 64;
  for (int i = 0; i < count && is_new; ++i) is_new = !(seen[i][0] == object && seen[i][1] == a->mSelector);
  if (is_new) {
    seen[count][0] = object;
    seen[count++][1] = a->mSelector;
  }
  pthread_mutex_unlock(&gLock);
  char sel[5], scope[5];
  if (is_new)
    os_log_debug(gLog, "object %u has no property '%{public}s' (scope '%{public}s', element %u)", object,
           fourcc(a->mSelector, sel), fourcc(a->mScope, scope), a->mElement);
}

static Boolean HasProperty(AudioServerPlugInDriverRef driver, AudioObjectID object, pid_t client,
                           const AudioObjectPropertyAddress* address) {
  UInt32 size = 0;
  bool has = property(object, address, 0, NULL, 0, &size, NULL) == kAudioHardwareNoError;
  if (!has) note_unknown(object, address);
  return has;
}

static OSStatus IsPropertySettable(AudioServerPlugInDriverRef driver, AudioObjectID object, pid_t client,
                                   const AudioObjectPropertyAddress* address, Boolean* outIsSettable) {
  UInt32 size = 0;
  OSStatus err = property(object, address, 0, NULL, 0, &size, NULL);
  if (err == kAudioHardwareNoError) *outIsSettable = settable(object, address->mSelector);
  return err;
}

static OSStatus GetPropertyDataSize(AudioServerPlugInDriverRef driver, AudioObjectID object, pid_t client,
                                    const AudioObjectPropertyAddress* address, UInt32 qualifierSize,
                                    const void* qualifier, UInt32* outDataSize) {
  return property(object, address, qualifierSize, qualifier, 0, outDataSize, NULL);
}

static OSStatus GetPropertyData(AudioServerPlugInDriverRef driver, AudioObjectID object, pid_t client,
                                const AudioObjectPropertyAddress* address, UInt32 qualifierSize, const void* qualifier,
                                UInt32 inDataSize, UInt32* outDataSize, void* outData) {
  if (!outData) return kAudioHardwareIllegalOperationError;
  return property(object, address, qualifierSize, qualifier, inDataSize, outDataSize, outData);
}

static OSStatus SetPropertyData(AudioServerPlugInDriverRef driver, AudioObjectID object, pid_t client,
                                const AudioObjectPropertyAddress* address, UInt32 qualifierSize, const void* qualifier,
                                UInt32 inDataSize, const void* inData) {
  char sel[5];
  os_log_debug(gLog, "set '%{public}s' of object %u (%u bytes)", fourcc(address->mSelector, sel), object, inDataSize);
  if (!settable(object, address->mSelector)) return kAudioHardwareUnsupportedOperationError;
  switch (address->mSelector) {
    case kAudioDevicePropertyNominalSampleRate:
      if (inDataSize != sizeof(Float64)) return kAudioHardwareBadPropertySizeError;
      return *(const Float64*)inData == kSampleRate ? kAudioHardwareNoError : kAudioHardwareIllegalOperationError;
    case kAudioStreamPropertyIsActive:
      return kAudioHardwareNoError;
    default: {  // the stream's format: there is one
      if (inDataSize != sizeof(AudioStreamBasicDescription)) return kAudioHardwareBadPropertySizeError;
      const AudioStreamBasicDescription* f = inData;
      bool same = f->mSampleRate == kFormat.mSampleRate && f->mFormatID == kFormat.mFormatID &&
                  f->mFormatFlags == kFormat.mFormatFlags && f->mChannelsPerFrame == kFormat.mChannelsPerFrame &&
                  f->mBitsPerChannel == kFormat.mBitsPerChannel;
      if (!same)
        os_log(gLog, "format refused: %.0f Hz, flags %#x, %u channels, %u bits", f->mSampleRate, f->mFormatFlags,
               f->mChannelsPerFrame, f->mBitsPerChannel);
      return same ? kAudioHardwareNoError : kAudioDeviceUnsupportedFormatError;
    }
  }
}

// ---- the driver ----

static HRESULT QueryInterface(void* driver, REFIID iid, LPVOID* outInterface);
static ULONG AddRef(void* driver) {
  pthread_mutex_lock(&gLock);
  ULONG n = ++gRefCount;
  pthread_mutex_unlock(&gLock);
  return n;
}
static ULONG Release(void* driver) {
  pthread_mutex_lock(&gLock);
  ULONG n = gRefCount ? --gRefCount : 0;
  pthread_mutex_unlock(&gLock);
  return n;
}

static OSStatus Initialize(AudioServerPlugInDriverRef driver, AudioServerPlugInHostRef host) {
  gHost = host;
  mach_timebase_info_data_t tb;
  mach_timebase_info(&tb);
  gHostTicksPerFrame = (1e9 / kSampleRate) * tb.denom / tb.numer;
  gSpeaker = open("/dev/idroid-audio", O_WRONLY | O_CLOEXEC);
  const UInt32 format[4] = {0x55414449 /* 'IDAU' */, (UInt32)kSampleRate, kChannels, 16};
  if (gSpeaker >= 0) write(gSpeaker, format, sizeof format);
  os_log(gLog, "device '%{public}@', %.0f Hz, %d channels, 16-bit: %{public}s", kDeviceUID, kSampleRate, kChannels,
         gSpeaker >= 0 ? "ready" : "no /dev/idroid-audio, the sound goes nowhere");
  gMic = open("/dev/idroid-mic", O_RDWR | O_NONBLOCK | O_CLOEXEC);
  os_log(gLog, "device '%{public}@', %.0f Hz, %d channels, 16-bit: %{public}s", kMicUID, kSampleRate, kChannels,
         gMic >= 0 ? "ready" : "no /dev/idroid-mic, it hears silence");
  gHaptics = access("/private/var/idroid/haptics-off", F_OK) != 0;
  if (gHaptics) gHaptic = open("/dev/idroid-haptic", O_WRONLY | O_CLOEXEC);
  os_log(gLog, "device '%{public}@': %{public}s", kHapticUID,
         !gHaptics      ? "switched off (haptics-off), not presented"
         : gHaptic >= 0 ? "ready"
                        : "no /dev/idroid-haptic, nothing vibrates");
  return kAudioHardwareNoError;
}

static OSStatus CreateDevice(AudioServerPlugInDriverRef driver, CFDictionaryRef description,
                             const AudioServerPlugInClientInfo* client, AudioObjectID* outDevice) {
  return kAudioHardwareUnsupportedOperationError;
}
static OSStatus DestroyDevice(AudioServerPlugInDriverRef driver, AudioObjectID device) {
  return kAudioHardwareUnsupportedOperationError;
}
static OSStatus AddDeviceClient(AudioServerPlugInDriverRef driver, AudioObjectID device,
                                const AudioServerPlugInClientInfo* client) {
  return kAudioHardwareNoError;
}
static OSStatus RemoveDeviceClient(AudioServerPlugInDriverRef driver, AudioObjectID device,
                                   const AudioServerPlugInClientInfo* client) {
  return kAudioHardwareNoError;
}
static OSStatus PerformDeviceConfigurationChange(AudioServerPlugInDriverRef driver, AudioObjectID device, UInt64 action,
                                                 void* info) {
  return kAudioHardwareNoError;
}
static OSStatus AbortDeviceConfigurationChange(AudioServerPlugInDriverRef driver, AudioObjectID device, UInt64 action,
                                               void* info) {
  return kAudioHardwareNoError;
}

// Tells the host whether the microphone is wanted (it records only while it is).
static void mic_wanted(bool on) {
  pthread_mutex_lock(&gMicLock);
  gMicHead = gMicCount = 0;
  gMicPrimed = false;
  pthread_mutex_unlock(&gMicLock);
  if (gMic < 0) return;
  UInt8 rec[kMicRecordBytes];
  while (read(gMic, rec, sizeof rec) > 0) {  // what is left from before: stale
  }
  const UInt8 b = on;
  write(gMic, &b, 1);
}

// Tells the host to vibrate for `ms` at `strength` (1..255), or to stop (0).
static void haptic_record(UInt32 ms, UInt32 strength) {
  gHapticOn = strength > 0;
  if (gHaptic < 0) return;
  const UInt32 rec[4] = {0x50484449 /* 'IDHP' */, ms, strength, 0};
  write(gHaptic, rec, sizeof rec);  // not taken: lost, as a late buzz would be
}

// What the server played to the haptic actuator in one IO cycle, as a strength: the cycle's
// loudest sample, from a 1% floor (below it: nothing) up to 255.
static void haptic_cycle(const SInt16* samples, UInt32 frames) {
  UInt32 peak = 0;
  for (UInt32 i = 0; i < frames * kChannels; ++i) {
    SInt32 v = samples[i];
    UInt32 m = (UInt32)(v < 0 ? -v : v);
    if (m > peak) peak = m;
  }
  if (peak < 328) {
    if (gHapticOn) haptic_record(0, 0);
    return;
  }
  UInt32 strength = peak * 255 / 32768;
  UInt32 ms = (UInt32)((frames * 1000 + (UInt32)kSampleRate - 1) / (UInt32)kSampleRate);
  haptic_record(ms ? ms : 1, strength ? strength : 1);
}

static OSStatus StartIO(AudioServerPlugInDriverRef driver, AudioObjectID device, UInt32 client) {
  if (!is_device(device)) return kAudioHardwareBadObjectError;
  const int d = device_index(device);
  pthread_mutex_lock(&gLock);
  bool first = gIO[d].clients++ == 0;
  if (first) {
    gIO[d].periods = 0;
    gIO[d].anchor = mach_absolute_time();
  }
  UInt32 n = gIO[d].clients;
  pthread_mutex_unlock(&gLock);
  if (first && device == kObjMic) mic_wanted(true);
  os_log(gLog, "%{public}s IO started (client %u, %u running)", kDeviceNames[d], client, n);
  return kAudioHardwareNoError;
}

static OSStatus StopIO(AudioServerPlugInDriverRef driver, AudioObjectID device, UInt32 client) {
  if (!is_device(device)) return kAudioHardwareBadObjectError;
  const int d = device_index(device);
  pthread_mutex_lock(&gLock);
  bool last = gIO[d].clients == 1;
  if (gIO[d].clients) --gIO[d].clients;
  UInt32 n = gIO[d].clients;
  pthread_mutex_unlock(&gLock);
  if (last && device == kObjMic) mic_wanted(false);
  if (last && device == kObjHaptic) haptic_record(0, 0);  // whatever was playing has stopped
  os_log(gLog, "%{public}s IO stopped (client %u, %u running)", kDeviceNames[d], client, n);
  return kAudioHardwareNoError;
}

// The clock: sample kPeriodFrames * n was at the anchor plus n periods of host time.
static OSStatus GetZeroTimeStamp(AudioServerPlugInDriverRef driver, AudioObjectID device, UInt32 client,
                                 Float64* outSampleTime, UInt64* outHostTime, UInt64* outSeed) {
  if (!is_device(device)) return kAudioHardwareBadObjectError;
  const Float64 ticks_per_period = gHostTicksPerFrame * kPeriodFrames;
  const int d = device_index(device);
  pthread_mutex_lock(&gLock);
  UInt64 now = mach_absolute_time();
  if (gIO[d].anchor + (UInt64)((gIO[d].periods + 1) * ticks_per_period) <= now) ++gIO[d].periods;
  *outSampleTime = (Float64)(gIO[d].periods * kPeriodFrames);
  *outHostTime = gIO[d].anchor + (UInt64)(gIO[d].periods * ticks_per_period);
  *outSeed = 1;
  pthread_mutex_unlock(&gLock);
  return kAudioHardwareNoError;
}

static OSStatus WillDoIOOperation(AudioServerPlugInDriverRef driver, AudioObjectID device, UInt32 client,
                                  UInt32 operation, Boolean* outWillDo, Boolean* outWillDoInPlace) {
  *outWillDo = device == kObjMic ? operation == kAudioServerPlugInIOOperationReadInput
                                 : operation == kAudioServerPlugInIOOperationWriteMix;
  *outWillDoInPlace = true;
  return kAudioHardwareNoError;
}

static OSStatus BeginIOOperation(AudioServerPlugInDriverRef driver, AudioObjectID device, UInt32 client,
                                 UInt32 operation, UInt32 frames, const AudioServerPlugInIOCycleInfo* cycle) {
  return kAudioHardwareNoError;
}

// `frames` of what the host's microphone sent into `out`, silence where there is none yet.
static void read_mic(void* out, UInt32 frames) {
  UInt8* dst = out;
  pthread_mutex_lock(&gMicLock);
  UInt8 rec[kMicRecordBytes];
  ssize_t r;
  while (gMic >= 0 && (r = read(gMic, rec, sizeof rec)) > 0) {
    UInt32 n = (UInt32)r / kBytesPerFrame;
    for (UInt32 i = 0; i < n; ++i) {
      if (gMicCount == kMicRingFrames) {  // full: the oldest goes
        gMicHead = (gMicHead + 1) % kMicRingFrames;
        --gMicCount;
      }
      memcpy(gMicRing + ((gMicHead + gMicCount) % kMicRingFrames) * kBytesPerFrame, rec + i * kBytesPerFrame,
             kBytesPerFrame);
      ++gMicCount;
    }
  }
  if (gMicCount > kMicKeep) {  // late: catch up
    gMicHead = (gMicHead + gMicCount - kMicTrim) % kMicRingFrames;
    gMicCount = kMicTrim;
  }
  if (gMicCount >= kMicPrime) gMicPrimed = true;
  UInt32 take = gMicPrimed ? (gMicCount < frames ? gMicCount : frames) : 0;
  for (UInt32 i = 0; i < take; ++i) {
    memcpy(dst + i * kBytesPerFrame, gMicRing + gMicHead * kBytesPerFrame, kBytesPerFrame);
    gMicHead = (gMicHead + 1) % kMicRingFrames;
  }
  gMicCount -= take;
  if (take < frames) {
    memset(dst + (size_t)take * kBytesPerFrame, 0, (size_t)(frames - take) * kBytesPerFrame);
    if (gMicPrimed) gMicPrimed = false;  // ran dry: wait for some again
  }
  pthread_mutex_unlock(&gMicLock);
}

static OSStatus DoIOOperation(AudioServerPlugInDriverRef driver, AudioObjectID device, AudioObjectID stream,
                              UInt32 client, UInt32 operation, UInt32 frames, const AudioServerPlugInIOCycleInfo* cycle,
                              void* mainBuffer, void* secondaryBuffer) {
  if (operation == kAudioServerPlugInIOOperationReadInput && stream == kObjMicStream) {
    read_mic(mainBuffer, frames);
    return kAudioHardwareNoError;
  }
  if (operation == kAudioServerPlugInIOOperationWriteMix && stream == kObjHapticStream) {
    haptic_cycle(mainBuffer, frames);
    return kAudioHardwareNoError;
  }
  if (operation != kAudioServerPlugInIOOperationWriteMix || stream != kObjStream) return kAudioHardwareNoError;
  // The mix, in the stream's format. A write that is not taken (nobody reads fast enough)
  // is a cycle lost: this thread does not wait.
  if (gSpeaker >= 0) write(gSpeaker, mainBuffer, (size_t)frames * kBytesPerFrame);
  return kAudioHardwareNoError;
}

static OSStatus EndIOOperation(AudioServerPlugInDriverRef driver, AudioObjectID device, UInt32 client, UInt32 operation,
                               UInt32 frames, const AudioServerPlugInIOCycleInfo* cycle) {
  return kAudioHardwareNoError;
}

static AudioServerPlugInDriverInterface gInterface = {
    NULL,
    QueryInterface,
    AddRef,
    Release,
    Initialize,
    CreateDevice,
    DestroyDevice,
    AddDeviceClient,
    RemoveDeviceClient,
    PerformDeviceConfigurationChange,
    AbortDeviceConfigurationChange,
    HasProperty,
    IsPropertySettable,
    GetPropertyDataSize,
    GetPropertyData,
    SetPropertyData,
    StartIO,
    StopIO,
    GetZeroTimeStamp,
    WillDoIOOperation,
    BeginIOOperation,
    DoIOOperation,
    EndIOOperation,
};
static AudioServerPlugInDriverInterface* gInterfacePtr = &gInterface;
static AudioServerPlugInDriverRef gDriver = &gInterfacePtr;

static HRESULT QueryInterface(void* driver, REFIID iid, LPVOID* outInterface) {
  CFUUIDRef wanted = CFUUIDCreateFromUUIDBytes(NULL, iid);
  bool ours = CFEqual(wanted, IUnknownUUID) || CFEqual(wanted, kAudioServerPlugInDriverInterfaceUUID);
  CFRelease(wanted);
  if (!ours) {
    *outInterface = NULL;
    return E_NOINTERFACE;
  }
  AddRef(driver);
  *outInterface = gDriver;
  return S_OK;
}

// The factory named in Info.plist (CFPlugInFactories).
void* IDroidAudio_Create(CFAllocatorRef allocator, CFUUIDRef requestedType) {
  if (!CFEqual(requestedType, kAudioServerPlugInTypeUUID)) return NULL;
  if (!gLog) gLog = os_log_create("dev.idroid.audio", "driver");
  return gDriver;
}
