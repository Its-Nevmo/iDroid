// SPDX-License-Identifier: GPL-3.0-or-later

// The camera shim (docs/camera.md, stage 2): this device's camera for an iOS app that takes
// frames through AVCaptureVideoDataOutput or shows them in an AVCaptureVideoPreviewLayer.
//
// iOS's own camera path ends at the ISP, which iDroid does not have, so AVFoundation in the
// app finds no camera. ikernel inserts this library into the programs --camera-apps names
// (DYLD_INSERT_LIBRARIES; none by default). It then:
//   - answers AVCaptureDevice's lookups, when they find nothing, with one device of its own
//     (back or front, as asked), and camera access as granted;
//   - takes that device's AVCaptureDeviceInput out of the real session's hands: a session
//     that has it does not start the firmware's capture (cameracaptured), it reads
//     /dev/idroid-camera (kernel/hostlink.h) instead;
//   - hands each frame, as an IOSurface-backed NV12 CVPixelBuffer in a CMSampleBuffer, to
//     every AVCaptureVideoDataOutput delegate of the session, on its queue, and shows it in
//     every AVCaptureVideoPreviewLayer of the session.
//   - answers an audio device lookup that finds nothing with a microphone of its own, whose
//     input in the session gives movie files a sound track (an AudioQueue on the default
//     input: this phone's microphone through the audio server);
//   - tells the app, as AVFoundation does (a runtime error, access denied), when Android
//     refuses the camera: the permission refused, or no such camera;
//   - answers AVCapturePhotoOutput's capturePhotoWithSettings:delegate: on such a session
//     with the latest frame, upright, as a JPEG photo.
// Preview layers show the frames turned upright (and mirrored for the front camera); the
// sample buffers stay in the sensor's orientation, as an iPhone's do. AVCaptureMovieFileOutput
// records H.264 (with AAC sound where the session has the microphone); zoom and the focus
// point reach Android's camera. Exposure and white balance controls, torch and flash are not
// answered: those calls reach AVFoundation as before.
//
// Everything here is looked up at run time: a firmware whose AVFoundation differs gets a log
// line in the app's stderr and the app as it was, not a crash.
#import <AVFoundation/AVFoundation.h>
#import <AudioToolbox/AudioToolbox.h>
#import <CoreMedia/CoreMedia.h>
#import <CoreVideo/CoreVideo.h>
#import <Foundation/Foundation.h>
#import <ImageIO/ImageIO.h>
#import <QuartzCore/QuartzCore.h>
#include <math.h>
#include <errno.h>
#include <fcntl.h>
#include <mach/mach_time.h>
#include <objc/runtime.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static const char kDevice[] = "/dev/idroid-camera";
static const uint32_t kFrameMagic = 0x46434449;  // 'IDCF'
static const uint32_t kRefusedMagic = 0x44434449;  // 'IDCD'
static const size_t kChunk = 32768;              // kCameraChunk

static void say(NSString* what) { fprintf(stderr, "idroid-camshim: %s\n", what.UTF8String); }

// ---- the device ----

// AVCaptureDevice has no public initializer: instances of this subclass are made with
// +alloc alone (no initializer runs) and answer what apps ask of a camera.
@interface IDroidCaptureDevice : AVCaptureDevice
@property(nonatomic) AVCaptureDevicePosition idroidPosition;
@property(nonatomic) BOOL idroidMicrophone;  // the microphone, for movie files' sound
@property(atomic) CGFloat idroidZoom;
@property(atomic) CGPoint idroidFocusPoint, idroidExposurePoint;
@property(atomic) AVCaptureFocusMode idroidFocusMode;
@end

static void send_lens(IDroidCaptureDevice* device);
static const CGFloat kMaxZoom = 10;

@implementation IDroidCaptureDevice
- (NSString*)uniqueID {
  if (self.idroidMicrophone) return @"dev.idroid.microphone";
  return self.idroidPosition == AVCaptureDevicePositionFront ? @"dev.idroid.camera.front" : @"dev.idroid.camera.back";
}
- (NSString*)modelID { return @"iDroid Camera"; }
- (NSString*)localizedName {
  if (self.idroidMicrophone) return @"iPhone Microphone";
  return self.idroidPosition == AVCaptureDevicePositionFront ? @"Front Camera" : @"Back Camera";
}
- (AVCaptureDevicePosition)position { return self.idroidPosition; }
- (AVCaptureDeviceType)deviceType {
  return self.idroidMicrophone ? AVCaptureDeviceTypeMicrophone : AVCaptureDeviceTypeBuiltInWideAngleCamera;
}
- (BOOL)hasMediaType:(AVMediaType)mediaType {
  return [mediaType isEqualToString:self.idroidMicrophone ? AVMediaTypeAudio : AVMediaTypeVideo];
}
- (BOOL)isConnected { return YES; }
- (BOOL)isSuspended { return NO; }
- (BOOL)hasTorch { return NO; }
- (BOOL)hasFlash { return NO; }
- (BOOL)lockForConfiguration:(NSError**)error { return YES; }
- (void)unlockForConfiguration { }
- (BOOL)supportsAVCaptureSessionPreset:(AVCaptureSessionPreset)preset { return YES; }
- (BOOL)isFocusModeSupported:(AVCaptureFocusMode)mode { return YES; }  // locked, auto, continuous
- (BOOL)isFocusPointOfInterestSupported { return YES; }
- (BOOL)isExposurePointOfInterestSupported { return YES; }
- (CGPoint)focusPointOfInterest { return self.idroidFocusPoint; }
- (CGPoint)exposurePointOfInterest { return self.idroidExposurePoint; }
- (void)setFocusPointOfInterest:(CGPoint)p {
  self.idroidFocusPoint = p;
  send_lens(self);
}
- (void)setExposurePointOfInterest:(CGPoint)p { self.idroidExposurePoint = p; }
- (BOOL)isAdjustingFocus { return NO; }
- (BOOL)isSmoothAutoFocusSupported { return NO; }
- (BOOL)isAutoFocusRangeRestrictionSupported { return NO; }
- (BOOL)isExposureModeSupported:(AVCaptureExposureMode)mode { return mode == AVCaptureExposureModeContinuousAutoExposure; }
- (BOOL)isWhiteBalanceModeSupported:(AVCaptureWhiteBalanceMode)mode {
  return mode == AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance;
}
- (AVCaptureFocusMode)focusMode { return self.idroidFocusMode; }
- (AVCaptureExposureMode)exposureMode { return AVCaptureExposureModeContinuousAutoExposure; }
- (AVCaptureWhiteBalanceMode)whiteBalanceMode { return AVCaptureWhiteBalanceModeContinuousAutoWhiteBalance; }
- (void)setFocusMode:(AVCaptureFocusMode)mode {
  self.idroidFocusMode = mode;
  send_lens(self);
}
- (void)setExposureMode:(AVCaptureExposureMode)mode { }
- (void)setWhiteBalanceMode:(AVCaptureWhiteBalanceMode)mode { }
- (NSArray*)formats { return @[]; }
- (CGFloat)videoZoomFactor { return self.idroidZoom < 1 ? 1 : self.idroidZoom; }
- (void)setVideoZoomFactor:(CGFloat)factor {
  self.idroidZoom = factor < 1 ? 1 : factor > kMaxZoom ? kMaxZoom : factor;
  send_lens(self);
}
- (CGFloat)minAvailableVideoZoomFactor { return 1; }
- (CGFloat)maxAvailableVideoZoomFactor { return kMaxZoom; }
- (void)rampToVideoZoomFactor:(CGFloat)factor withRate:(float)rate { self.videoZoomFactor = factor; }
- (void)cancelVideoZoomRamp { }
- (BOOL)isRampingVideoZoom { return NO; }
- (NSString*)description { return [NSString stringWithFormat:@"<IDroidCaptureDevice %@>", self.localizedName]; }
@end

static IDroidCaptureDevice* g_devices[2];  // back, front

static IDroidCaptureDevice* device_at(AVCaptureDevicePosition position) {
  int i = position == AVCaptureDevicePositionFront ? 1 : 0;
  @synchronized([IDroidCaptureDevice class]) {
    if (!g_devices[i]) {
      IDroidCaptureDevice* d = [IDroidCaptureDevice alloc];
      d.idroidPosition = i ? AVCaptureDevicePositionFront : AVCaptureDevicePositionBack;
      d.idroidZoom = 1;
      d.idroidFocusPoint = d.idroidExposurePoint = CGPointMake(0.5, 0.5);
      d.idroidFocusMode = AVCaptureFocusModeContinuousAutoFocus;
      g_devices[i] = d;
    }
    return g_devices[i];
  }
}

static NSArray* all_devices(void) {
  return @[ device_at(AVCaptureDevicePositionBack), device_at(AVCaptureDevicePositionFront) ];
}

static IDroidCaptureDevice* microphone(void) {
  static IDroidCaptureDevice* mic;
  @synchronized([IDroidCaptureDevice class]) {
    if (!mic) {
      mic = [IDroidCaptureDevice alloc];
      mic.idroidMicrophone = YES;
      mic.idroidPosition = AVCaptureDevicePositionUnspecified;
      mic.idroidZoom = 1;
    }
    return mic;
  }
}

// Why Android gave no camera (kernel/hostlink.h 'IDCD'): 0 none, 1 no permission, 2 no such
// camera. Access is reported denied after a 1, for the rest of the process.
static volatile int g_refused;

// ---- the input ----

@interface IDroidDeviceInput : AVCaptureDeviceInput
@property(nonatomic, strong) IDroidCaptureDevice* idroidDevice;
@end

@implementation IDroidDeviceInput
- (AVCaptureDevice*)device { return self.idroidDevice; }
- (NSArray*)ports { return @[]; }
@end

static IDroidDeviceInput* input_for(IDroidCaptureDevice* device) {
  IDroidDeviceInput* in = [IDroidDeviceInput alloc];
  in.idroidDevice = device;
  return in;
}

// ---- what a session that has our input holds ----

@interface IDroidSessionState : NSObject
@property(nonatomic, strong) IDroidDeviceInput* input;
@property(nonatomic, strong) IDroidDeviceInput* audioInput;  // the shim's microphone, for movie files
@property(nonatomic, strong) NSMutableArray* outputs;       // AVCaptureVideoDataOutput
@property(nonatomic, strong) NSHashTable* previewLayers;    // AVCaptureVideoPreviewLayer, weak
@property(nonatomic, strong) NSMutableArray* photoOutputs;  // AVCapturePhotoOutput
@property(nonatomic, strong) NSMutableArray* movieOutputs;  // AVCaptureMovieFileOutput
@property(atomic) BOOL running;
@property(atomic) int fd;
// The latest whole frame, kept while the session has a photo output.
@property(nonatomic, strong) NSData* last;
@property(nonatomic) uint32_t lastWidth, lastHeight, lastFlags;
@end

@implementation IDroidSessionState
- (instancetype)init {
  if ((self = [super init])) {
    _outputs = [NSMutableArray array];
    _photoOutputs = [NSMutableArray array];
    _movieOutputs = [NSMutableArray array];
    _previewLayers = [NSHashTable weakObjectsHashTable];
    _fd = -1;
  }
  return self;
}
@end

// A weak reference, for an associated object that must not keep its target alive.
@interface IDroidWeak : NSObject
@property(nonatomic, weak) id target;
@end
@implementation IDroidWeak
@end

static const uint32_t kTurnShift = 8, kMirrored = 1u << 10;  // kernel/hostlink.h

static const void* kStateKey = &kStateKey;
static const void* kSessionKey = &kSessionKey;  // a photo output's session (IDroidWeak)
static const void* kUprightKey = &kUprightKey;  // a preview layer's own sublayer
static const void* kDelegateKey = &kDelegateKey;
static const void* kQueueKey = &kQueueKey;

static IDroidSessionState* state_of(id session, BOOL make) {
  IDroidSessionState* s = objc_getAssociatedObject(session, kStateKey);
  if (!s && make) {
    s = [IDroidSessionState new];
    objc_setAssociatedObject(session, kStateKey, s, OBJC_ASSOCIATION_RETAIN);
  }
  return s;
}

// ---- movie files ----

// One AVCaptureMovieFileOutput recording: the frames, as H.264, into the file the app named,
// through AVAssetWriter, and, where the session has the shim's microphone, the sound as AAC
// from an AudioQueue on the default input (the audio server's Microphone device, which is
// this phone's microphone: guest/audio, kernel/hostlink.h).
@interface IDroidRecorder : NSObject
@property(nonatomic, strong) AVAssetWriter* writer;
@property(nonatomic, strong) AVAssetWriterInput* input;
@property(nonatomic, strong) AVAssetWriterInputPixelBufferAdaptor* adaptor;
@property(nonatomic, strong) NSURL* url;
@property(nonatomic, weak) id<AVCaptureFileOutputRecordingDelegate> delegate;
@property(nonatomic, strong) id strongDelegate;  // held until the recording ends, as AVFoundation does
@property(nonatomic, strong) dispatch_queue_t queue;
@property(nonatomic) CMTime first, last;
@property(nonatomic) BOOL started, stopping;
@property(nonatomic) BOOL withAudio;              // the session has the shim's microphone
@property(nonatomic, strong) AVAssetWriterInput* audio;
@property(nonatomic) uint64_t hostAtFirst;        // mach_absolute_time at the first frame
@property(nonatomic) AudioQueueRef queueRef;      // the microphone's queue while recording
@property(nonatomic) CMAudioFormatDescriptionRef audioFormat;
@end

@implementation IDroidRecorder
@end

static const void* kRecorderKey = &kRecorderKey;

static CGAffineTransform upright_transform(uint32_t flags) {
  unsigned turns = (flags >> kTurnShift) & 3;
  return CGAffineTransformMakeRotation((CGFloat)turns * M_PI / 2);
}

// A frame to the recording (on its queue): the writer starts at the first one, sized by it.
static void record_frame(AVCaptureMovieFileOutput* output, IDroidRecorder* r, CVPixelBufferRef pb, uint32_t w,
                         uint32_t h, uint32_t flags, CMTime t) {
  if (r.stopping) return;
  if (!r.started) {
    NSString* ext = r.url.pathExtension.lowercaseString;
    AVFileType type = [ext isEqualToString:@"mp4"] || [ext isEqualToString:@"m4v"] ? AVFileTypeMPEG4 : AVFileTypeQuickTimeMovie;
    [[NSFileManager defaultManager] removeItemAtURL:r.url error:nil];
    NSError* error = nil;
    r.writer = [AVAssetWriter assetWriterWithURL:r.url fileType:type error:&error];
    NSDictionary* settings = @{AVVideoCodecKey : AVVideoCodecTypeH264, AVVideoWidthKey : @(w), AVVideoHeightKey : @(h)};
    r.input = [AVAssetWriterInput assetWriterInputWithMediaType:AVMediaTypeVideo outputSettings:settings];
    r.input.expectsMediaDataInRealTime = YES;
    r.input.transform = upright_transform(flags);
    r.adaptor = [AVAssetWriterInputPixelBufferAdaptor assetWriterInputPixelBufferAdaptorWithAssetWriterInput:r.input
                                                                                 sourcePixelBufferAttributes:nil];
    if (!r.writer || ![r.writer canAddInput:r.input]) {
      say([NSString stringWithFormat:@"movie: cannot write %@: %@", r.url.path, error]);
      r.stopping = YES;
      return;
    }
    [r.writer addInput:r.input];
    if (r.withAudio) {
      NSDictionary* aac = @{AVFormatIDKey : @(kAudioFormatMPEG4AAC), AVSampleRateKey : @48000,
                            AVNumberOfChannelsKey : @1, AVEncoderBitRateKey : @96000};
      AVAssetWriterInput* a = [AVAssetWriterInput assetWriterInputWithMediaType:AVMediaTypeAudio outputSettings:aac];
      a.expectsMediaDataInRealTime = YES;
      if ([r.writer canAddInput:a]) {
        [r.writer addInput:a];
        r.audio = a;
      } else {
        say(@"movie: no sound track (the writer refused it)");
      }
    }
    [r.writer startWriting];
    [r.writer startSessionAtSourceTime:t];
    r.first = t;
    r.hostAtFirst = mach_absolute_time();
    r.started = YES;
    id<AVCaptureFileOutputRecordingDelegate> d = r.delegate;
    NSURL* url = r.url;
    if ([d respondsToSelector:@selector(captureOutput:didStartRecordingToOutputFileAtURL:fromConnections:)])
      dispatch_async(dispatch_get_main_queue(), ^{
        [d captureOutput:output didStartRecordingToOutputFileAtURL:url fromConnections:@[]];
      });
  }
  if (r.input.readyForMoreMediaData && [r.adaptor appendPixelBuffer:pb withPresentationTime:t]) r.last = t;
}

static const UInt32 kMicRate = 48000, kMicFrames = 1024;  // a buffer: about 21 ms

static uint64_t host_to_ns(uint64_t t) {
  static mach_timebase_info_data_t tb;
  if (!tb.denom) mach_timebase_info(&tb);
  return t * tb.numer / tb.denom;
}

// A microphone buffer to the recording (on its queue), timed against the first frame.
static void record_sound(IDroidRecorder* r, NSData* pcm, uint64_t host) {
  if (!r.started || r.stopping || !r.audio || !r.audio.readyForMoreMediaData || !r.audioFormat) return;
  if (host < r.hostAtFirst) return;  // before the movie starts
  CMTime pts = CMTimeAdd(r.first, CMTimeMake((int64_t)host_to_ns(host - r.hostAtFirst), 1000000000));
  CMBlockBufferRef block = NULL;
  if (CMBlockBufferCreateWithMemoryBlock(kCFAllocatorDefault, NULL, pcm.length, kCFAllocatorDefault, NULL, 0,
                                         pcm.length, 0, &block) != noErr)
    return;
  CMBlockBufferReplaceDataBytes(pcm.bytes, block, 0, pcm.length);
  CMSampleBufferRef sb = NULL;
  if (CMAudioSampleBufferCreateReadyWithPacketDescriptions(kCFAllocatorDefault, block, r.audioFormat,
                                                           (CMItemCount)(pcm.length / 2), pts, NULL, &sb) == noErr) {
    [r.audio appendSampleBuffer:sb];
    CFRelease(sb);
  }
  CFRelease(block);
}

static void mic_callback(void* user, AudioQueueRef q, AudioQueueBufferRef buf, const AudioTimeStamp* start,
                         UInt32 npackets, const AudioStreamPacketDescription* desc) {
  IDroidRecorder* r = (__bridge IDroidRecorder*)user;
  if (buf->mAudioDataByteSize && !r.stopping) {
    uint64_t host = start && (start->mFlags & kAudioTimeStampHostTimeValid) ? start->mHostTime : mach_absolute_time();
    NSData* pcm = [NSData dataWithBytes:buf->mAudioData length:buf->mAudioDataByteSize];
    dispatch_async(r.queue, ^{ record_sound(r, pcm, host); });
  }
  if (!r.stopping) AudioQueueEnqueueBuffer(q, buf, 0, NULL);
}

// The microphone on, for the recording: 48 kHz mono 16-bit. Without it, a movie has no sound.
static void start_sound(IDroidRecorder* r) {
  AudioStreamBasicDescription f = {0};
  f.mSampleRate = kMicRate;
  f.mFormatID = kAudioFormatLinearPCM;
  f.mFormatFlags = kLinearPCMFormatFlagIsSignedInteger | kLinearPCMFormatFlagIsPacked;
  f.mChannelsPerFrame = 1;
  f.mBitsPerChannel = 16;
  f.mBytesPerFrame = f.mBytesPerPacket = 2;
  f.mFramesPerPacket = 1;
  CMAudioFormatDescriptionRef fmt = NULL;
  if (CMAudioFormatDescriptionCreate(kCFAllocatorDefault, &f, 0, NULL, 0, NULL, NULL, &fmt) != noErr) return;
  r.audioFormat = fmt;
  AudioQueueRef q = NULL;
  // The queue's callbacks hold the recorder through r.queue's blocks; the recorder outlives the
  // queue (stop_sound disposes of it before the recording ends).
  OSStatus e = AudioQueueNewInput(&f, mic_callback, (__bridge void*)r, NULL, NULL, 0, &q);
  if (e != noErr) {
    say([NSString stringWithFormat:@"movie: no microphone (AudioQueueNewInput %d): no sound track", (int)e]);
    return;
  }
  for (int i = 0; i < 4; ++i) {
    AudioQueueBufferRef b = NULL;
    if (AudioQueueAllocateBuffer(q, kMicFrames * 2, &b) == noErr) AudioQueueEnqueueBuffer(q, b, 0, NULL);
  }
  if ((e = AudioQueueStart(q, NULL)) != noErr) {
    say([NSString stringWithFormat:@"movie: the microphone did not start (%d): no sound track", (int)e]);
    AudioQueueDispose(q, true);
    return;
  }
  r.queueRef = q;
}

static void stop_sound(IDroidRecorder* r) {
  if (r.queueRef) {
    AudioQueueStop(r.queueRef, true);
    AudioQueueDispose(r.queueRef, true);
    r.queueRef = NULL;
  }
}

// Ends the recording (on its queue) and tells the delegate, with an error where nothing was written.
static void finish_recording(AVCaptureMovieFileOutput* output, IDroidRecorder* r) {
  r.stopping = YES;  // where nothing came, or the writer could not start, the delegate gets an error
  stop_sound(r);
  void (^tell)(NSError*) = ^(NSError* error) {
    id<AVCaptureFileOutputRecordingDelegate> d = r.delegate;
    NSURL* url = r.url;
    dispatch_async(dispatch_get_main_queue(), ^{
      [d captureOutput:output didFinishRecordingToOutputFileAtURL:url fromConnections:@[] error:error];
      r.strongDelegate = nil;
    });
  };
  if (!r.started) {
    if (r.audioFormat) {
      CFRelease(r.audioFormat);
      r.audioFormat = NULL;
    }
    tell([NSError errorWithDomain:AVFoundationErrorDomain code:AVErrorNoDataCaptured userInfo:nil]);
    return;
  }
  [r.input markAsFinished];
  [r.audio markAsFinished];
  [r.writer finishWritingWithCompletionHandler:^{
    if (r.audioFormat) {
      CFRelease(r.audioFormat);
      r.audioFormat = NULL;
    }
    tell(r.writer.status == AVAssetWriterStatusCompleted ? nil : r.writer.error);
  }];
}

// ---- frames ----

static uint8_t clamp8(int v) { return v < 0 ? 0 : v > 255 ? 255 : (uint8_t)v; }

// Full-range NV12 to BGRA (BT.601), `row` bytes a row of `dst`.
static void to_bgra(const uint8_t* nv12, uint32_t w, uint32_t h, uint8_t* dst, size_t row) {
  const uint8_t* cb = nv12 + (size_t)w * h;
  for (uint32_t r = 0; r < h; ++r) {
    uint8_t* o = dst + r * row;
    const uint8_t* yr = nv12 + (size_t)r * w;
    const uint8_t* cr = cb + (size_t)(r / 2) * w;
    for (uint32_t x = 0; x < w; ++x) {
      int y = yr[x], u = cr[x & ~1u] - 128, v = cr[(x & ~1u) + 1] - 128;
      o[4 * x + 0] = clamp8(y + ((454 * u) >> 8));
      o[4 * x + 1] = clamp8(y - ((88 * u + 183 * v) >> 8));
      o[4 * x + 2] = clamp8(y + ((359 * v) >> 8));
      o[4 * x + 3] = 255;
    }
  }
}

// The frame upright (turned, mirrored as its flags say) as a CGImage; NULL on failure.
static CGImageRef upright_image(const uint8_t* nv12, uint32_t w, uint32_t h, uint32_t flags) {
  CGColorSpaceRef rgb = CGColorSpaceCreateDeviceRGB();
  const CGBitmapInfo info = kCGBitmapByteOrder32Little | (CGBitmapInfo)kCGImageAlphaNoneSkipFirst;
  CGContextRef raw = CGBitmapContextCreate(NULL, w, h, 8, (size_t)w * 4, rgb, info);
  CGImageRef sensor = NULL, out = NULL;
  if (raw) {
    to_bgra(nv12, w, h, CGBitmapContextGetData(raw), CGBitmapContextGetBytesPerRow(raw));
    sensor = CGBitmapContextCreateImage(raw);
    CGContextRelease(raw);
  }
  unsigned turns = (flags >> kTurnShift) & 3;
  BOOL mirrored = (flags & kMirrored) != 0;
  size_t ow = turns & 1 ? h : w, oh = turns & 1 ? w : h;
  CGContextRef c = sensor ? CGBitmapContextCreate(NULL, ow, oh, 8, ow * 4, rgb, info) : NULL;
  if (c) {
    // Core Graphics' origin is at the bottom left: a clockwise turn on the screen is a
    // negative angle here.
    CGContextTranslateCTM(c, ow / 2.0, oh / 2.0);
    if (mirrored) CGContextScaleCTM(c, -1, 1);
    CGContextRotateCTM(c, -(CGFloat)turns * M_PI / 2);
    CGContextDrawImage(c, CGRectMake(-(CGFloat)w / 2, -(CGFloat)h / 2, w, h), sensor);
    out = CGBitmapContextCreateImage(c);
    CGContextRelease(c);
  }
  if (sensor) CGImageRelease(sensor);
  CGColorSpaceRelease(rgb);
  return out;
}

// One whole NV12 frame as a CMSampleBuffer in `format` (full-range NV12, or 32BGRA, which
// many apps ask of AVCaptureVideoDataOutput), and its pixel buffer, for the preview layers.
static CMSampleBufferRef sample_from(const uint8_t* nv12, uint32_t w, uint32_t h, uint64_t ns, OSType format,
                                     CVPixelBufferRef* out) {
  NSDictionary* attrs = @{(id)kCVPixelBufferIOSurfacePropertiesKey : @{}};
  CVPixelBufferRef pb = NULL;
  if (CVPixelBufferCreate(kCFAllocatorDefault, w, h, format, (__bridge CFDictionaryRef)attrs, &pb) != kCVReturnSuccess)
    return NULL;
  CVPixelBufferLockBaseAddress(pb, 0);
  const uint8_t* cb = nv12 + (size_t)w * h;
  if (format == kCVPixelFormatType_32BGRA) {
    to_bgra(nv12, w, h, CVPixelBufferGetBaseAddress(pb), CVPixelBufferGetBytesPerRow(pb));
  } else {
    uint8_t* y = CVPixelBufferGetBaseAddressOfPlane(pb, 0);
    size_t yRow = CVPixelBufferGetBytesPerRowOfPlane(pb, 0);
    for (uint32_t r = 0; r < h; ++r) memcpy(y + r * yRow, nv12 + (size_t)r * w, w);
    uint8_t* c = CVPixelBufferGetBaseAddressOfPlane(pb, 1);
    size_t cRow = CVPixelBufferGetBytesPerRowOfPlane(pb, 1);
    for (uint32_t r = 0; r < h / 2; ++r) memcpy(c + r * cRow, cb + (size_t)r * w, w);
  }
  CVPixelBufferUnlockBaseAddress(pb, 0);

  CMVideoFormatDescriptionRef fmt = NULL;
  CMSampleBufferRef sb = NULL;
  if (CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, pb, &fmt) == noErr) {
    CMSampleTimingInfo t = {.duration = kCMTimeInvalid,
                            .presentationTimeStamp = CMTimeMake((int64_t)ns, 1000000000),
                            .decodeTimeStamp = kCMTimeInvalid};
    CMSampleBufferCreateReadyWithImageBuffer(kCFAllocatorDefault, pb, fmt, &t, &sb);
    CFRelease(fmt);
  }
  if (sb && out) *out = (CVPixelBufferRef)CFRetain(pb);
  CFRelease(pb);
  return sb;
}

static const void* kConnectionKey = &kConnectionKey;

// A connection to hand delegates (Swift's signature has it non-optional): the output's own
// where it has one, else one made with no ports, else nil.
static AVCaptureConnection* connection_for(AVCaptureVideoDataOutput* o) {
  AVCaptureConnection* c = objc_getAssociatedObject(o, kConnectionKey);
  if (c) return c;
  @try {
    c = [o connectionWithMediaType:AVMediaTypeVideo];
    if (!c) c = [AVCaptureConnection connectionWithInputPorts:@[] output:o];
  } @catch (NSException* e) {
    c = nil;
  }
  if (c) objc_setAssociatedObject(o, kConnectionKey, c, OBJC_ASSOCIATION_RETAIN);
  return c;
}

// The frame to every video data output (in the pixel format it asked for) and preview layer.
// The layer's own sublayer, turned and sized so that the frame fills the layer upright.
static void show_upright(CALayer* layer, IOSurfaceRef surface, uint32_t flags) {
  CALayer* up = objc_getAssociatedObject(layer, kUprightKey);
  if (!up) {
    up = [CALayer layer];
    up.contentsGravity = kCAGravityResizeAspectFill;
    up.masksToBounds = YES;
    [layer addSublayer:up];
    layer.masksToBounds = YES;
    objc_setAssociatedObject(layer, kUprightKey, up, OBJC_ASSOCIATION_RETAIN);
  }
  unsigned turns = (flags >> kTurnShift) & 3;
  CGRect b = layer.bounds;
  up.bounds = turns & 1 ? CGRectMake(0, 0, b.size.height, b.size.width) : CGRectMake(0, 0, b.size.width, b.size.height);
  up.position = CGPointMake(CGRectGetMidX(b), CGRectGetMidY(b));
  CATransform3D t = CATransform3DMakeRotation((CGFloat)turns * M_PI / 2, 0, 0, 1);
  if (flags & kMirrored) t = CATransform3DConcat(t, CATransform3DMakeScale(-1, 1, 1));
  up.transform = t;
  up.contents = (__bridge id)surface;
}

static void deliver(IDroidSessionState* st, const uint8_t* nv12, uint32_t w, uint32_t h, uint32_t flags, uint64_t ns) {
  NSArray* outputs;
  NSArray* layers;
  NSArray* movies;
  BOOL keep;
  @synchronized(st) {
    outputs = [st.outputs copy];
    layers = st.previewLayers.allObjects;
    movies = [st.movieOutputs copy];
    keep = st.photoOutputs.count > 0;
  }
  if (keep) {
    NSData* copy = [NSData dataWithBytes:nv12 length:(size_t)w * h * 3 / 2];
    @synchronized(st) {
      st.last = copy;
      st.lastWidth = w;
      st.lastHeight = h;
      st.lastFlags = flags;
    }
  }
  CMSampleBufferRef made[2] = {NULL, NULL};  // NV12, BGRA: each made once a frame, if asked
  CVPixelBufferRef nv12pb = NULL, ignored = NULL;
  for (AVCaptureVideoDataOutput* o in outputs) {
    id<AVCaptureVideoDataOutputSampleBufferDelegate> d = objc_getAssociatedObject(o, kDelegateKey);
    dispatch_queue_t q = objc_getAssociatedObject(o, kQueueKey);
    if (!d || !q || ![d respondsToSelector:@selector(captureOutput:didOutputSampleBuffer:fromConnection:)]) continue;
    NSNumber* asked = o.videoSettings[(id)kCVPixelBufferPixelFormatTypeKey];
    int bgra = asked && asked.unsignedIntValue == kCVPixelFormatType_32BGRA;
    if (!made[bgra])
      made[bgra] = sample_from(nv12, w, h, ns,
                               bgra ? kCVPixelFormatType_32BGRA : kCVPixelFormatType_420YpCbCr8BiPlanarFullRange,
                               bgra ? &ignored : &nv12pb);
    CMSampleBufferRef sb = made[bgra];
    if (!sb) continue;
    AVCaptureConnection* c = connection_for(o);
    CFRetain(sb);
    dispatch_async(q, ^{
      [d captureOutput:o didOutputSampleBuffer:sb fromConnection:c];
      CFRelease(sb);
    });
  }
  NSMutableArray* recording = [NSMutableArray array];
  for (AVCaptureMovieFileOutput* m in movies) {
    IDroidRecorder* r = objc_getAssociatedObject(m, kRecorderKey);
    if (r && !r.stopping) [recording addObject:m];
  }
  if ((layers.count || recording.count) && !made[0])
    made[0] = sample_from(nv12, w, h, ns, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, &nv12pb);
  if (nv12pb) {
    CMTime t = CMTimeMake((int64_t)ns, 1000000000);
    for (AVCaptureMovieFileOutput* m in recording) {
      IDroidRecorder* r = objc_getAssociatedObject(m, kRecorderKey);
      CVPixelBufferRef held = (CVPixelBufferRef)CFRetain(nv12pb);
      dispatch_async(r.queue, ^{
        record_frame(m, r, held, w, h, flags, t);
        CFRelease(held);
      });
    }
  }
  CVPixelBufferRef pb = nv12pb;
  IOSurfaceRef surface = pb ? CVPixelBufferGetIOSurface(pb) : NULL;
  if (layers.count && surface) {
    CFRetain(pb);  // holds the surface until the layers have it
    dispatch_async(dispatch_get_main_queue(), ^{
      [CATransaction begin];
      [CATransaction setDisableActions:YES];
      for (CALayer* l in layers) show_upright(l, CVPixelBufferGetIOSurface(pb), flags);
      [CATransaction commit];
      CFRelease(pb);
    });
  }
  for (int i = 0; i < 2; ++i)
    if (made[i]) CFRelease(made[i]);
  if (nv12pb) CFRelease(nv12pb);
  if (ignored) CFRelease(ignored);
}

// The session's runtime error, as AVFoundation posts one, for a camera that cannot be had:
// no Android permission (AVErrorApplicationIsNotAuthorizedToUseDevice) or none at all.
static void refused(id session, uint32_t why) {
  NSInteger code = why == 1 ? AVErrorApplicationIsNotAuthorizedToUseDevice : AVErrorDeviceNotConnected;
  say(why == 1 ? @"Android refused the camera (no permission)" : @"Android has no such camera");
  NSError* error = [NSError errorWithDomain:AVFoundationErrorDomain code:code userInfo:nil];
  dispatch_async(dispatch_get_main_queue(), ^{
    [[NSNotificationCenter defaultCenter] postNotificationName:AVCaptureSessionRuntimeErrorNotification
                                                        object:session
                                                      userInfo:@{AVCaptureSessionErrorKey : error}];
  });
}

// The session's reader: frames from the device until the session stops.
static void* reader_main(void* arg) {
  id session = (__bridge_transfer id)arg;
  IDroidSessionState* st = state_of(session, NO);
  int fd = st.fd;
  uint8_t* rec = malloc(kChunk);
  uint8_t* frame = NULL;
  size_t cap = 0, have = 0, need = 0;
  uint32_t w = 0, h = 0, flags = 0;
  uint64_t ns = 0;
  BOOL in_frame = NO;
  unsigned long frames = 0;
  while (st.running) {
    struct pollfd p = {fd, POLLIN, 0};
    if (poll(&p, 1, 200) <= 0) continue;
    ssize_t r = read(fd, rec, kChunk);
    if (r < 0) {
      if (errno == EAGAIN || errno == EINTR) continue;
      break;
    }
    uint32_t magic = 0;
    if (r == 24) memcpy(&magic, rec, 4);
    if (r == 24 && magic == kRefusedMagic) {  // Android gives no camera: the app hears it, once
      uint32_t why;
      memcpy(&why, rec + 4, 4);
      BOOL first = g_refused == 0;
      g_refused = (int)why;
      if (first) refused(session, why);
      in_frame = NO;
      continue;
    }
    if (r == 24 && magic == kFrameMagic) {
      g_refused = 0;  // frames again (the permission granted since): access is as before
      memcpy(&w, rec + 4, 4);
      memcpy(&h, rec + 8, 4);
      memcpy(&flags, rec + 12, 4);
      memcpy(&ns, rec + 16, 8);
      need = (size_t)w * h * 3 / 2;
      if (need > cap) {
        free(frame);
        frame = malloc(need);
        cap = frame ? need : 0;
      }
      have = 0;
      in_frame = frame != NULL;
      continue;
    }
    if (!in_frame || have + (size_t)r > need) {
      in_frame = NO;
      continue;
    }
    memcpy(frame + have, rec, (size_t)r);
    have += (size_t)r;
    if (have < need) continue;
    in_frame = NO;
    @autoreleasepool {
      if (frames++ == 0) say([NSString stringWithFormat:@"first frame, %ux%u", w, h]);
      deliver(st, frame, w, h, flags, ns);
    }
  }
  free(frame);
  free(rec);
  return NULL;
}

// The device a reading session uses, and its camera's fd: where zoom and focus go.
static IDroidCaptureDevice* g_active_device;
static int g_active_fd = -1;

// The device's zoom and focus point to the camera, as a control record (kernel/hostlink.h),
// when a session reads its camera. Continuous focus at the middle is the camera's own.
static void send_lens(IDroidCaptureDevice* device) {
  @synchronized([IDroidCaptureDevice class]) {
    if (device != g_active_device || g_active_fd < 0) return;
    CGPoint p = device.idroidFocusPoint;
    BOOL own = device.idroidFocusMode == AVCaptureFocusModeContinuousAutoFocus && p.x == 0.5 && p.y == 0.5;
    float v[3] = {(float)device.videoZoomFactor, own ? -1.f : (float)p.x, own ? -1.f : (float)p.y};
    uint8_t rec[16] = {2};
    memcpy(rec + 4, v, sizeof v);
    write(g_active_fd, rec, sizeof rec);
  }
}

static BOOL start_reading(id session, IDroidSessionState* st) {
  if (st.running) return YES;
  int fd = open(kDevice, O_RDWR);
  if (fd < 0) {
    say([NSString stringWithFormat:@"cannot open %s: errno %d", kDevice, errno]);
    refused(session, 2);
    return NO;
  }
  BOOL front = st.input.idroidDevice.idroidPosition == AVCaptureDevicePositionFront;
  uint8_t ask[8] = {1, front ? 1 : 0};
  uint16_t w = 1280, h = 720, fps = 30;
  memcpy(ask + 2, &w, 2);
  memcpy(ask + 4, &h, 2);
  memcpy(ask + 6, &fps, 2);
  if (write(fd, ask, sizeof ask) != sizeof ask) {
    close(fd);
    return NO;
  }
  st.fd = fd;
  st.running = YES;
  pthread_t t;
  if (pthread_create(&t, NULL, reader_main, (__bridge_retained void*)session) != 0) {
    st.running = NO;
    close(fd);
    st.fd = -1;
    return NO;
  }
  pthread_detach(t);
  @synchronized([IDroidCaptureDevice class]) {
    g_active_device = st.input.idroidDevice;
    g_active_fd = fd;
  }
  send_lens(st.input.idroidDevice);
  say(@"session started on this device's camera");
  return YES;
}

static void stop_reading(IDroidSessionState* st) {
  if (!st.running) return;
  st.running = NO;
  int fd = st.fd;
  st.fd = -1;
  @synchronized([IDroidCaptureDevice class]) {
    if (g_active_fd == fd) {
      g_active_fd = -1;
      g_active_device = nil;
    }
  }
  uint8_t off[8] = {0};
  write(fd, off, sizeof off);
  // The reader polls at most 200 ms more; closing now ends its read with EBADF at worst.
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 500 * NSEC_PER_MSEC), dispatch_get_global_queue(0, 0), ^{
    close(fd);
  });
}

// ---- still photos ----

// AVCaptureResolvedPhotoSettings and AVCapturePhoto have no public initializers either:
// subclasses made with +alloc alone, answering what a photo's delegate reads.
@interface IDroidResolvedSettings : AVCaptureResolvedPhotoSettings
@property(nonatomic) int64_t idroidID;
@property(nonatomic) CMVideoDimensions idroidDimensions;
@end

@implementation IDroidResolvedSettings
- (int64_t)uniqueID { return self.idroidID; }
- (CMVideoDimensions)photoDimensions { return self.idroidDimensions; }
- (NSUInteger)expectedPhotoCount { return 1; }
@end

@interface IDroidCapturePhoto : AVCapturePhoto
@property(nonatomic, strong) NSData* idroidJPEG;
@property(nonatomic, strong) IDroidResolvedSettings* idroidResolved;
@property(nonatomic) CMTime idroidTime;
@property(nonatomic) CGImageRef idroidImage;  // owned: released in dealloc
@end

@implementation IDroidCapturePhoto
- (NSData*)fileDataRepresentation { return self.idroidJPEG; }
- (CGImageRef)CGImageRepresentation { return self.idroidImage; }
- (CMTime)timestamp { return self.idroidTime; }
- (NSDictionary*)metadata { return @{}; }
- (CVPixelBufferRef)pixelBuffer { return NULL; }
- (AVCaptureResolvedPhotoSettings*)resolvedSettings { return self.idroidResolved; }
- (NSInteger)photoCount { return 1; }
- (BOOL)isRawPhoto { return NO; }
- (void)dealloc {
  if (_idroidImage) CGImageRelease(_idroidImage);
}
@end

static NSData* jpeg_of(CGImageRef image) {
  NSMutableData* data = [NSMutableData data];
  CGImageDestinationRef dest = CGImageDestinationCreateWithData((__bridge CFMutableDataRef)data, CFSTR("public.jpeg"), 1, NULL);
  if (!dest) return nil;
  NSDictionary* props = @{(id)kCGImageDestinationLossyCompressionQuality : @0.9};
  CGImageDestinationAddImage(dest, image, (__bridge CFDictionaryRef)props);
  BOOL ok = CGImageDestinationFinalize(dest);
  CFRelease(dest);
  return ok ? data : nil;
}

// A photo of the session's latest frame to the delegate, through the calls a real capture
// makes, on a queue of their own.
static void take_photo(AVCapturePhotoOutput* output, IDroidSessionState* st, AVCapturePhotoSettings* settings,
                       id<AVCapturePhotoCaptureDelegate> d) {
  int64_t uid = settings ? settings.uniqueID : 0;
  dispatch_async(dispatch_get_global_queue(0, 0), ^{
    NSData* frame;
    uint32_t w, h, flags;
    @synchronized(st) {
      frame = st.last;
      w = st.lastWidth;
      h = st.lastHeight;
      flags = st.lastFlags;
    }
    IDroidResolvedSettings* resolved = [IDroidResolvedSettings alloc];
    resolved.idroidID = uid;
    BOOL turned = ((flags >> kTurnShift) & 1) != 0;
    resolved.idroidDimensions = (CMVideoDimensions){(int32_t)(turned ? h : w), (int32_t)(turned ? w : h)};
    if ([d respondsToSelector:@selector(captureOutput:willBeginCaptureForResolvedSettings:)])
      [d captureOutput:output willBeginCaptureForResolvedSettings:resolved];
    if ([d respondsToSelector:@selector(captureOutput:willCapturePhotoForResolvedSettings:)])
      [d captureOutput:output willCapturePhotoForResolvedSettings:resolved];
    if ([d respondsToSelector:@selector(captureOutput:didCapturePhotoForResolvedSettings:)])
      [d captureOutput:output didCapturePhotoForResolvedSettings:resolved];
    CGImageRef image = frame ? upright_image(frame.bytes, w, h, flags) : NULL;
    NSData* jpeg = image ? jpeg_of(image) : nil;
    NSError* error = nil;
    IDroidCapturePhoto* photo = [IDroidCapturePhoto alloc];
    if (jpeg) {
      photo.idroidJPEG = jpeg;
      photo.idroidImage = image;  // the photo releases it
      image = NULL;
      photo.idroidResolved = resolved;
      photo.idroidTime = CMClockGetTime(CMClockGetHostTimeClock());
    } else {
      error = [NSError errorWithDomain:AVFoundationErrorDomain code:AVErrorUnknown userInfo:nil];
      say(frame ? @"photo: cannot make the JPEG" : @"photo: no frame yet");
    }
    if (image) CGImageRelease(image);
    if ([d respondsToSelector:@selector(captureOutput:didFinishProcessingPhoto:error:)])
      [d captureOutput:output didFinishProcessingPhoto:photo error:error];
    if ([d respondsToSelector:@selector(captureOutput:didFinishCaptureForResolvedSettings:error:)])
      [d captureOutput:output didFinishCaptureForResolvedSettings:resolved error:error];
  });
}

// ---- swizzling ----

static IMP replace(Class cls, SEL sel, id block, BOOL classMethod) {
  Class target = classMethod ? object_getClass(cls) : cls;
  Method m = class_getInstanceMethod(target, sel);
  if (!m) {
    say([NSString stringWithFormat:@"no %c[%s %s]", classMethod ? '+' : '-', class_getName(cls), sel_getName(sel)]);
    return NULL;
  }
  IMP imp = imp_implementationWithBlock(block);
  // Our own implementation on this exact class, so a superclass's stays as it was.
  if (class_addMethod(target, sel, imp, method_getTypeEncoding(m))) return method_getImplementation(m);
  return method_setImplementation(m, imp);
}

static AVCaptureDevicePosition g_default_position = AVCaptureDevicePositionBack;

static void install(void) {
  Class D = [AVCaptureDevice class];
  __block IMP o_default = replace(D, @selector(defaultDeviceWithMediaType:), ^id(id cls, AVMediaType type) {
    id real = o_default ? ((id(*)(id, SEL, AVMediaType))o_default)(cls, @selector(defaultDeviceWithMediaType:), type) : nil;
    if (real) return real;
    if ([type isEqualToString:AVMediaTypeAudio]) return microphone();
    if (![type isEqualToString:AVMediaTypeVideo]) return nil;
    return device_at(g_default_position);
  }, YES);
  __block IMP o_typed = replace(D, @selector(defaultDeviceWithDeviceType:mediaType:position:),
      ^id(id cls, AVCaptureDeviceType dt, AVMediaType type, AVCaptureDevicePosition pos) {
        id real = o_typed ? ((id(*)(id, SEL, id, id, NSInteger))o_typed)(
                                cls, @selector(defaultDeviceWithDeviceType:mediaType:position:), dt, type, pos)
                          : nil;
        if (real) return real;
        if ([type isEqualToString:AVMediaTypeAudio]) return microphone();
        if (type && ![type isEqualToString:AVMediaTypeVideo]) return nil;
        return device_at(pos == AVCaptureDevicePositionFront ? pos : AVCaptureDevicePositionBack);
      }, YES);
  __block IMP o_with_id = replace(D, @selector(deviceWithUniqueID:), ^id(id cls, NSString* uid) {
    for (IDroidCaptureDevice* d in [all_devices() arrayByAddingObject:microphone()])
      if ([d.uniqueID isEqualToString:uid]) return d;
    return o_with_id ? ((id(*)(id, SEL, id))o_with_id)(cls, @selector(deviceWithUniqueID:), uid) : nil;
  }, YES);
  // Android's permission is the one asked, by the app, when a session first starts: granted
  // until Android has said no (g_refused), denied after.
  // The microphone stays iOS's own question (TCC), which the AudioQueue of a recording needs.
  __block IMP o_status = replace(D, @selector(authorizationStatusForMediaType:), ^NSInteger(id cls, AVMediaType type) {
    if (![type isEqualToString:AVMediaTypeVideo] && o_status)
      return ((NSInteger(*)(id, SEL, id))o_status)(cls, @selector(authorizationStatusForMediaType:), type);
    return g_refused == 1 ? AVAuthorizationStatusDenied : AVAuthorizationStatusAuthorized;
  }, YES);
  __block IMP o_request = replace(D, @selector(requestAccessForMediaType:completionHandler:),
      ^(id cls, AVMediaType type, void (^done)(BOOL)) {
        if (![type isEqualToString:AVMediaTypeVideo] && o_request) {
          ((void (*)(id, SEL, id, id))o_request)(cls, @selector(requestAccessForMediaType:completionHandler:), type, done);
          return;
        }
        BOOL granted = g_refused != 1;
        if (done) dispatch_async(dispatch_get_global_queue(0, 0), ^{ done(granted); });
      }, YES);

  Class DS = NSClassFromString(@"AVCaptureDeviceDiscoverySession");
  __block IMP o_devices = replace(DS, @selector(devices), ^NSArray*(id self) {
    NSArray* real = o_devices ? ((id(*)(id, SEL))o_devices)(self, @selector(devices)) : nil;
    if (real.count) return real;
    return all_devices();
  }, NO);

  Class I = [AVCaptureDeviceInput class];
  __block IMP o_input = replace(I, @selector(deviceInputWithDevice:error:), ^id(id cls, AVCaptureDevice* d, NSError** e) {
    if ([d isKindOfClass:[IDroidCaptureDevice class]]) return input_for((IDroidCaptureDevice*)d);
    return o_input ? ((id(*)(id, SEL, id, NSError**))o_input)(cls, @selector(deviceInputWithDevice:error:), d, e) : nil;
  }, YES);
  __block IMP o_init = replace(I, @selector(initWithDevice:error:), ^id(id self, AVCaptureDevice* d, NSError** e) {
    // An init returns its object retained, and a block's result is not: one more retain,
    // so that the caller's release balances. `self`, made by alloc and never initialized,
    // is left alone (a few bytes, once a session).
    if ([d isKindOfClass:[IDroidCaptureDevice class]])
      return (__bridge id)(__bridge_retained void*)input_for((IDroidCaptureDevice*)d);
    return o_init ? ((id(*)(id, SEL, id, NSError**))o_init)(self, @selector(initWithDevice:error:), d, e) : nil;
  }, NO);

  Class O = [AVCaptureVideoDataOutput class];
  __block IMP o_delegate = replace(O, @selector(setSampleBufferDelegate:queue:), ^(id self, id d, dispatch_queue_t q) {
    objc_setAssociatedObject(self, kDelegateKey, d, OBJC_ASSOCIATION_ASSIGN);
    objc_setAssociatedObject(self, kQueueKey, q, OBJC_ASSOCIATION_RETAIN);
    if (o_delegate) ((void (*)(id, SEL, id, dispatch_queue_t))o_delegate)(self, @selector(setSampleBufferDelegate:queue:), d, q);
  }, NO);

  Class S = [AVCaptureSession class];
  __block IMP o_can_in = replace(S, @selector(canAddInput:), ^BOOL(id self, AVCaptureInput* in) {
    if ([in isKindOfClass:[IDroidDeviceInput class]]) return YES;
    return o_can_in ? ((BOOL(*)(id, SEL, id))o_can_in)(self, @selector(canAddInput:), in) : NO;
  }, NO);
  __block IMP o_add_in = replace(S, @selector(addInput:), ^(id self, AVCaptureInput* in) {
    if ([in isKindOfClass:[IDroidDeviceInput class]]) {
      IDroidDeviceInput* mine = (IDroidDeviceInput*)in;
      if (mine.idroidDevice.idroidMicrophone) state_of(self, YES).audioInput = mine;
      else state_of(self, YES).input = mine;
      return;
    }
    if (o_add_in) ((void (*)(id, SEL, id))o_add_in)(self, @selector(addInput:), in);
  }, NO);
  __block IMP o_rm_in = replace(S, @selector(removeInput:), ^(id self, AVCaptureInput* in) {
    IDroidSessionState* st = state_of(self, NO);
    if (st && st.input == in) {
      stop_reading(st);
      st.input = nil;
      return;
    }
    if (st && st.audioInput == in) {
      st.audioInput = nil;
      return;
    }
    if (o_rm_in) ((void (*)(id, SEL, id))o_rm_in)(self, @selector(removeInput:), in);
  }, NO);
  __block IMP o_inputs = replace(S, @selector(inputs), ^NSArray*(id self) {
    NSArray* real = o_inputs ? ((id(*)(id, SEL))o_inputs)(self, @selector(inputs)) : @[];
    IDroidSessionState* st = state_of(self, NO);
    if (st.input) real = [real arrayByAddingObject:st.input];
    if (st.audioInput) real = [real arrayByAddingObject:st.audioInput];
    return real;
  }, NO);
  __block IMP o_can_out = replace(S, @selector(canAddOutput:), ^BOOL(id self, AVCaptureOutput* out) {
    if ([out isKindOfClass:[AVCaptureVideoDataOutput class]]) return YES;
    if (([out isKindOfClass:[AVCapturePhotoOutput class]] || [out isKindOfClass:[AVCaptureMovieFileOutput class]]) &&
        state_of(self, NO).input)
      return YES;
    return o_can_out ? ((BOOL(*)(id, SEL, id))o_can_out)(self, @selector(canAddOutput:), out) : NO;
  }, NO);
  __block IMP o_add_out = replace(S, @selector(addOutput:), ^(id self, AVCaptureOutput* out) {
    if ([out isKindOfClass:[AVCaptureVideoDataOutput class]]) {
      IDroidSessionState* st = state_of(self, YES);
      @synchronized(st) { [st.outputs addObject:out]; }
    } else if ([out isKindOfClass:[AVCapturePhotoOutput class]] || [out isKindOfClass:[AVCaptureMovieFileOutput class]]) {
      IDroidSessionState* st = state_of(self, YES);
      BOOL photo = [out isKindOfClass:[AVCapturePhotoOutput class]];
      @synchronized(st) { [photo ? st.photoOutputs : st.movieOutputs addObject:out]; }
      IDroidWeak* w = [IDroidWeak new];
      w.target = self;
      objc_setAssociatedObject(out, kSessionKey, w, OBJC_ASSOCIATION_RETAIN);
    }
    @try {
      if (o_add_out) ((void (*)(id, SEL, id))o_add_out)(self, @selector(addOutput:), out);
    } @catch (NSException* e) {
      say([NSString stringWithFormat:@"addOutput: %@ (kept for this device's camera)", e.reason]);
    }
  }, NO);
  __block IMP o_rm_out = replace(S, @selector(removeOutput:), ^(id self, AVCaptureOutput* out) {
    IDroidSessionState* st = state_of(self, NO);
    if (st) @synchronized(st) {
        [st.outputs removeObject:out];
        [st.photoOutputs removeObject:out];
        [st.movieOutputs removeObject:out];
        if (!st.photoOutputs.count) st.last = nil;
      }
    @try {
      if (o_rm_out) ((void (*)(id, SEL, id))o_rm_out)(self, @selector(removeOutput:), out);
    } @catch (NSException* e) {
    }
  }, NO);
  __block IMP o_start = replace(S, @selector(startRunning), ^(id self) {
    IDroidSessionState* st = state_of(self, NO);
    if (st.input) {
      if (start_reading(self, st))
        dispatch_async(dispatch_get_main_queue(), ^{
          [[NSNotificationCenter defaultCenter] postNotificationName:AVCaptureSessionDidStartRunningNotification
                                                              object:self];
        });
      return;
    }
    if (o_start) ((void (*)(id, SEL))o_start)(self, @selector(startRunning));
  }, NO);
  __block IMP o_stop = replace(S, @selector(stopRunning), ^(id self) {
    IDroidSessionState* st = state_of(self, NO);
    if (st.input) {
      BOOL was = st.running;
      stop_reading(st);
      if (was)
        dispatch_async(dispatch_get_main_queue(), ^{
          [[NSNotificationCenter defaultCenter] postNotificationName:AVCaptureSessionDidStopRunningNotification
                                                              object:self];
        });
      return;
    }
    if (o_stop) ((void (*)(id, SEL))o_stop)(self, @selector(stopRunning));
  }, NO);
  __block IMP o_running = replace(S, @selector(isRunning), ^BOOL(id self) {
    IDroidSessionState* st = state_of(self, NO);
    if (st.input) return st.running;
    return o_running ? ((BOOL(*)(id, SEL))o_running)(self, @selector(isRunning)) : NO;
  }, NO);

  Class P = [AVCapturePhotoOutput class];
  __block IMP o_capture = replace(P, @selector(capturePhotoWithSettings:delegate:), ^(id self, AVCapturePhotoSettings* settings,
                                                                                    id<AVCapturePhotoCaptureDelegate> d) {
    IDroidWeak* w = objc_getAssociatedObject(self, kSessionKey);
    IDroidSessionState* st = w.target ? state_of(w.target, NO) : nil;
    if (st.input) {
      take_photo(self, st, settings, d);
      return;
    }
    if (o_capture)
      ((void (*)(id, SEL, id, id))o_capture)(self, @selector(capturePhotoWithSettings:delegate:), settings, d);
  }, NO);

  Class M = [AVCaptureMovieFileOutput class];
  __block IMP o_record = replace(M, @selector(startRecordingToOutputFileURL:recordingDelegate:),
      ^(id self, NSURL* url, id<AVCaptureFileOutputRecordingDelegate> d) {
        IDroidWeak* w = objc_getAssociatedObject(self, kSessionKey);
        IDroidSessionState* st = w.target ? state_of(w.target, NO) : nil;
        if (!st.input) {
          if (o_record)
            ((void (*)(id, SEL, id, id))o_record)(self, @selector(startRecordingToOutputFileURL:recordingDelegate:), url, d);
          return;
        }
        IDroidRecorder* old = objc_getAssociatedObject(self, kRecorderKey);
        if (old && !old.stopping) return;  // one at a time, as AVFoundation
        IDroidRecorder* r = [IDroidRecorder new];
        r.url = url;
        r.delegate = d;
        r.strongDelegate = d;
        r.queue = dispatch_queue_create("dev.idroid.camshim.movie", NULL);
        r.withAudio = st.audioInput != nil;
        objc_setAssociatedObject(self, kRecorderKey, r, OBJC_ASSOCIATION_RETAIN);
        if (r.withAudio) start_sound(r);
      }, NO);
  __block IMP o_stop_rec = replace(M, @selector(stopRecording), ^(id self) {
    IDroidRecorder* r = objc_getAssociatedObject(self, kRecorderKey);
    if (!r) {
      if (o_stop_rec) ((void (*)(id, SEL))o_stop_rec)(self, @selector(stopRecording));
      return;
    }
    if (r.stopping && r.started) return;
    dispatch_async(r.queue, ^{ finish_recording(self, r); });
  }, NO);
  __block IMP o_is_rec = replace(M, @selector(isRecording), ^BOOL(id self) {
    IDroidRecorder* r = objc_getAssociatedObject(self, kRecorderKey);
    if (r) return !r.stopping;
    return o_is_rec ? ((BOOL(*)(id, SEL))o_is_rec)(self, @selector(isRecording)) : NO;
  }, NO);
  __block IMP o_url = replace(M, @selector(outputFileURL), ^NSURL*(id self) {
    IDroidRecorder* r = objc_getAssociatedObject(self, kRecorderKey);
    if (r) return r.url;
    return o_url ? ((id(*)(id, SEL))o_url)(self, @selector(outputFileURL)) : nil;
  }, NO);
  __block IMP o_dur = replace(M, @selector(recordedDuration), ^CMTime(id self) {
    IDroidRecorder* r = objc_getAssociatedObject(self, kRecorderKey);
    if (r) return r.started ? CMTimeSubtract(r.last, r.first) : kCMTimeZero;
    return o_dur ? ((CMTime(*)(id, SEL))o_dur)(self, @selector(recordedDuration)) : kCMTimeZero;
  }, NO);

  Class L = [AVCaptureVideoPreviewLayer class];
  __block IMP o_set_session = replace(L, @selector(setSession:), ^(id self, AVCaptureSession* session) {
    if (session) {
      IDroidSessionState* st = state_of(session, YES);
      @synchronized(st) { [st.previewLayers addObject:self]; }
    }
    if (o_set_session) ((void (*)(id, SEL, id))o_set_session)(self, @selector(setSession:), session);
  }, NO);
  __block IMP o_init_session = replace(L, @selector(initWithSession:), ^id(id self, AVCaptureSession* session) {
    id layer = o_init_session ? ((id(*)(id, SEL, id))o_init_session)(self, @selector(initWithSession:), session) : nil;
    if (layer && session) {
      IDroidSessionState* st = state_of(session, YES);
      @synchronized(st) { [st.previewLayers addObject:layer]; }
    }
    return layer;
  }, NO);
}

__attribute__((constructor)) static void idroid_camshim_init(void) {
  @autoreleasepool {
    if (!NSClassFromString(@"AVCaptureDevice")) {
      say(@"no AVFoundation in this program: nothing to do");
      return;
    }
    const char* pos = getenv("IDROID_CAMERA_DEFAULT");
    if (pos && !strcmp(pos, "front")) g_default_position = AVCaptureDevicePositionFront;
    install();
    say(@"installed");
  }
}
