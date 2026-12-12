// SPDX-License-Identifier: GPL-3.0-or-later

// The host's end of the device's panel. The phone has a display and a touch sensor wired
// to the SoC; here both end at a Unix domain socket (--panel-socket, used by the Android
// app in its private directory) or a TCP socket on the loopback interface (--panel-port,
// used by tools/panel.py), where host programs take the frames the framebuffer presents
// and send the touches the digitizer reports.
//
// Server to client, 16-byte headers:
//   a frame: u32 'IDFB', u32 width, u32 height, u32 sequence, then width * height * 4
//     bytes of RGBA (sent when the picture is not the one sent last);
//   the panel's power: u32 'IDPW', u32 on, u32 refresh rate, u32 0 (off: the screen is dark
//     whatever the last frame was; the rate, in Hz, is how often iOS draws at most, which
//     is what the client's screen should refresh at: 0 from a server that does not say);
//   a motion sensor's rate: u32 'IDSR', u32 sensor (1 accelerometer, 2 gyro, 3 magnetometer,
//     4 device motion, 5 orientation), u32 microseconds between the samples iOS wants of it,
//     0: none (sensor off), u32 0. Sent when it changes and, for the sensors that are on, to
//     a client that connects.
// Client to server, 20 bytes each but 'IDDM':
//   a touch change: u32 'IDTC', u32 finger, u32 phase (0 down, 1 move, 2 up, 3 cancel), f32 x,
//     f32 y (0..1 across the panel, origin top left);
//   when the touch changes and sensor samples that follow happened: u32 'IDTM', u64
//     nanoseconds of the host's monotonic clock (CLOCK_MONOTONIC, which Android's input
//     events are stamped with), u64 0. A screen gives a frame's samples all at once:
//     without their times iOS sees them bunched, and a finger's speed is taken from the
//     times. 0, and a client that never says: each happened when it arrived;
//   a button change: u32 'IDKY', u32 HID usage page, u32 usage, u32 down, u32 0;
//   a wheel's turn: u32 'IDCR', f32 how far (a watch's Digital Crown: positive scrolls
//     down, in the units of a scroll event, about a point each), then zeros;
//   a motion sensor's sample: u32 'IDSN', u32 sensor (as 'IDSR'), f32 x, f32 y, f32 z, in
//     iOS's terms: the device's axes (x to the right, y to the top of the screen, z out of
//     it), and g (the phone lying face up reads z -1), radians a second (counterclockwise
//     about the axis seen from its end), microtesla. Orientation: x is which way up the phone
//     is held, as UIDeviceOrientation numbers it (1 portrait, 2 upside down, 3 landscape with
//     the top to the left, 4 to the right, 5 face up, 6 face down), sent when it changes;
//   a device motion sample, 48 bytes: u32 'IDDM', f32 attitude (a quaternion x, y, z, w, from
//     a reference frame with z vertical to the device's axes), f32 rotation rate x, y, z
//     (radians a second, without the gyro's bias), f32 user acceleration x, y, z (g, without
//     gravity, as the accelerometer's), u32 0;
//   which pictures it takes: u32 'IDNP', u32 1, then zeros: none that the GPU's host shows
//     itself (the display link, kernel/display_link.h), which the app that shows those has
//     no use for. With u32 0, every picture again.
//   the accelerometer: u32 'IDAC', f32 x, f32 y, f32 z, u32 0: acceleration in g on the
//     device's axes as iOS has them (x to the right of the portrait screen, y to its top, z
//     out of the glass; at rest, gravity reads -1 on the axis that points up);
//   the gyroscope: u32 'IDGY', f32 x, f32 y, f32 z, u32 0: rotation rate in radians a second
//     about the same axes (counterclockwise looking down the axis is positive).
//     Both come about fifty times a second while the client's sensors run.
// All little-endian. The process whose framebuffer or digitizer client comes first
// (backboardd) serves the socket.
//
// The speaker ends at a second socket (--audio-socket, or the TCP port after the panel's). The audio driver in
// the guest (guest/audio) writes what the audio server mixes for the built-in speaker to
// /dev/idroid-audio: 16 bytes that say what the samples are (u32 'IDAU', u32 sample rate,
// u32 channels, u32 bits per sample), then interleaved PCM, one write per IO cycle while
// there is sound. The process that opens the device (audiomxd) serves the socket: a client
// gets the 16 bytes, then the samples as they are played. One that does not keep up loses
// whole cycles, never part of one.
//
// The microphone ends at a third socket, on the port after the speaker's. The same driver
// opens /dev/idroid-mic and writes one-byte records to it: 1 when the audio server starts
// taking input from the microphone, 0 when it stops. The socket's client gets each change as
// u32 'IDMC', u32 on (and the current state as it connects); while on, it sends what this
// device's microphone hears as kMicRate Hz, kMicChannels-channel, 16-bit little-endian PCM,
// with no header. The guest reads it from the device in records of kMicRecordBytes; one the
// guest has no room for is lost. The process that opens the device (audiomxd) serves the
// socket.
//
// The camera ends at a fourth socket, on the port after the microphone's (experimental, see
// docs/camera.md). A guest program opens /dev/idroid-camera and writes 8-byte records to it:
// u8 on, u8 facing (0 back, 1 front), u16 width, u16 height, u16 frames a second. The
// socket's client gets each change as u32 'IDCC', u32 on, u32 facing, u32 width, u32 height,
// u32 fps (and the current state as it connects); while on, it sends frames, each a 24-byte
// header, u32 'IDCF', u32 width, u32 height, u32 format (kCameraNV12 in the low byte; bits
// 8-9: quarter turns clockwise that make the picture upright on the phone held upright,
// kCameraTurnShift; bit 10: mirrored, a front camera's, kCameraMirrored), u64 nanoseconds of
// CLOCK_MONOTONIC when the sensor took it, then width * height * 3 / 2 bytes of NV12 (the
// luma plane, then interleaved Cb Cr at half size), in the sensor's orientation. The guest
// reads each frame from the device as the same 24-byte header in one record, then the
// pixels in records of at most kCameraChunk bytes. A frame the guest has no room for loses
// its remaining records: a header that comes before a frame is whole starts a new one. The
// process that opens the device serves the socket.
// The guest may also write 16-byte control records: u8 2, three bytes of 0, f32 zoom (1 and
// up: the middle 1/zoom of the picture), f32 focus point x, f32 y (0..1 across the frame as
// the sensor gives it; -1: none, the camera's own continuous focus). The client gets each
// change, and the current one as it connects, as u32 'IDCZ', f32 zoom, f32 x, f32 y, u32 0,
// u32 0.
// A client that cannot give the camera asked for says so instead of sending frames: u32
// 'IDCD', u32 why (1: no permission, 2: no such camera), 16 bytes of 0. The guest reads it as
// a 24-byte record, as it reads a frame's header.
//
// The vibrator: the guest's /dev/idroid-haptic records go straight to the app's
// haptic.sock (bsd.cpp open_haptic, tiann/iDroid#448).
// The battery's fuel gauge uses a Unix socket in the Android app's private directory.
// The host's battery (Android's BatteryManager) is the phone's. The client writes one 40-byte
// record whenever it changes: u32 'IDBT', then i32 each: percent, BatteryManager status,
// plugged (BatteryManager.BATTERY_PLUGGED_* bits), present, temperature (0.1 degrees
// Celsius), millivolts, milliamps (into the battery: negative while it discharges), the
// charge left in mAh and the charge cycles (-1 each: not known). The first process (launchd)
// serves it from the start: a process reads whether there is a battery once (MobileGestalt's
// gas-gauge-battery, from BatteryInstalled), so the first reading must come before them.
//
// The camera LED torch uses a second Unix socket in the Android app's private directory
// (--torch-socket, served from the first process). Client (Android's TorchLink) to server,
// 16-byte status records: u32 'IDTS', u32 flags (bit 0 available, bit 1 on, bit 2 has flash,
// bit 3 capability reported, bit 4 bridge enabled),
// u32 max strength (API 33+ FLASH_INFO_STRENGTH_MAXIMUM_LEVEL, 1 if on/off only, 0 if no
// flash), f32 level (0..1). Server to client, 12-byte request records: u32 'IDTR', u32 op
// (0: explicit off, 1: on, 2: release if still owned by iDroid), f32 level (0..1). All
// little-endian; peer UID checked with SO_PEERCRED. Guest processes open /dev/idroid-torch
// (kernel/torch.h) to read status and write requests (op 0 or 1).
#pragma once
#include <cstddef>
#include <cstdint>

namespace idroid::hostlink {

inline constexpr int kDefaultPort = 27042;
extern int g_port;        // --panel-port; 0: no TCP socket
extern int g_refresh_hz;  // --refresh: the panel's refresh rate

// Optional Unix domain socket paths (--panel-socket, --audio-socket).
bool set_panel_socket(const char* path);
bool set_audio_socket(const char* path);
// The motion sensors, by their number in 'IDSR' and 'IDSN'.
enum Sensor : int { kAccelerometer = 1, kGyro = 2, kMagnetometer = 3, kDeviceMotion = 4, kOrientation = 5 };
inline constexpr int kSensors = 5;

struct Input {
  enum Kind : uint32_t { kTouch, kKey, kDisconnected, kWheel, kSensor, kDeviceMotion } kind;
  int source;  // panel connection that owns the contact until lift or disconnect
  uint32_t a, b;  // touch: finger, phase; key: usage page << 16 | usage, down; sensor: Sensor
  float x, y, z;  // touch: x, y; wheel: y, how far; sensor: x, y, z
  float motion[10];  // device motion: attitude x, y, z, w, rotation rate, user acceleration
  uint64_t time_ns;  // touch, sensor, device motion: when, on the host's monotonic clock (0: now)
};
using InputSink = void (*)(const Input&);

// Starts serving (once per process). Input goes to the sink, on the link's thread.
void start();
void set_input_sink(InputSink sink);

// Serves the battery link from the first process, which lives as long as the system: the
// gauge has its first reading before the processes that read it start. Readings go to
// kernel/battery.h.
bool serve_battery(const char* path);
void battery_before_fork();
void battery_after_fork(bool child);

// The panel's and the speaker's listeners: a forked child closes its copies (a process that
// does not serve them must not keep their ports).
void listen_before_fork();
void listen_after_fork(bool child);
// Serves the Wi-Fi link from the first process: Android's WifiLink writes 88-byte
// 'IDWF' records (4-byte magic + wifi::Report) whenever host Wi-Fi state changes.
bool serve_wifi(const char* path);
void wifi_before_fork();
void wifi_after_fork(bool child);
// Serves the torch link from the first process. Status goes to and requests come from
// kernel/torch.h.
bool serve_torch(const char* path);
void torch_before_fork();
void torch_after_fork(bool child);

// Internal poll-loop state for the torch link (exposed for host unit testing).
struct TorchSession {
  int ls = -1;
  int wake = -1;
  uint32_t uid = 0;
  int32_t self_host_pid = 0;
  int client = -1;
  int owner_pidfd = -1;
  int32_t watched_pid = 0;
  uint8_t rec[16] = {};
  size_t have = 0;
  uint32_t sent_cmd_gen = 0;

  void clear_owner_watch();
  bool sync_owner_watch(uint32_t op, int32_t owner_pid);
  void drop_client();
  void send_desired();
  bool handle_poll(short ls_revents, short wake_revents, short client_revents, short owner_revents,
                   int polled_client, int polled_owner_pidfd, int32_t polled_owner_pid);
  void shutdown();
};

// The panel is switched on or off (it starts on).
void power(bool on);

// How often iOS wants a motion sensor's samples (microseconds between them, 0: none).
void sensor_interval(Sensor sensor, uint32_t us);

// The picture: what the framebuffer shows now, BGRA8 or RGBA16F rows. The link
// reads it between lock and unlock (lock: false if there is none), when it is told the
// picture changed and has a client to send it to: at most kMaxFps times a second, and
// not at all if what it reads is what it sent last.
struct Picture {
  const uint8_t* pixels;
  uint32_t width, height;
  uint64_t bytes_per_row;
  bool rgba16f;
};
inline constexpr int kMaxFps = 30;
void set_scanout(bool (*lock)(Picture*), void (*unlock)());
// The picture changed. `shown_by_host`: the GPU's host shows this one itself, so only a client
// that takes those too reads it.
void changed(bool shown_by_host = false);

// Opens the speaker (kAudioDevice in devfs): the descriptor the guest writes to, with
// O_CLOEXEC if asked. Writes never wait. -1 with errno on failure.
inline constexpr char kAudioDevice[] = "/dev/idroid-audio";
int audio_open(bool cloexec);

// Opens the microphone (kMicDevice in devfs): records of samples to read, and the on/off
// records to write. Neither waits. -1 with errno on failure.
inline constexpr char kMicDevice[] = "/dev/idroid-mic";
inline constexpr uint32_t kMicRate = 48000, kMicChannels = 2;
inline constexpr uint32_t kMicRecordBytes = kMicRate / 100 * kMicChannels * 2;  // 10 ms
int mic_open(bool cloexec);

// Opens the camera (kCameraDevice in devfs): the control records to write, the frames' records
// to read. Neither waits. -1 with errno on failure.
inline constexpr char kCameraDevice[] = "/dev/idroid-camera";
inline constexpr uint32_t kCameraNV12 = 0;
inline constexpr uint32_t kCameraTurnShift = 8, kCameraMirrored = 1u << 10;
inline constexpr uint32_t kCameraChunk = 32768;
inline constexpr uint32_t kCameraMaxSide = 4096;
int camera_open(bool cloexec);

// The speaker's volume, from the driver in the guest to the app that plays its sound:
// /dev/idroid-volume, 8-byte records, u32 'IDVL' and f32 (0..1), one when iOS's volume
// changes. The app reads them from a socket beside the root (g_volume_socket).
inline constexpr char kVolumeDevice[] = "/dev/idroid-volume";
inline constexpr uint32_t kVolumeMagic = 0x4C564449;  // 'IDVL'
extern const char* g_volume_socket;
int volume_open(bool cloexec);
void volume_before_fork();
void volume_after_fork(bool child);

}  // namespace idroid::hostlink
