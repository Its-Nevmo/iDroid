// SPDX-License-Identifier: GPL-3.0-or-later

#include "signals.h"
#include "hostlink.h"

#include <arpa/inet.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <sys/file.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstring>
#include <mutex>
#ifdef __aarch64__
#include <arm_neon.h>
#endif
#include <ctime>
#include <vector>

#include "battery.h"
#include "wifi.h"
#include "log.h"

namespace idroid::hostlink {
int g_port = kDefaultPort;
int g_refresh_hz = 60;
namespace {

char g_panel_socket[sizeof(sockaddr_un::sun_path)] = {};
char g_audio_socket[sizeof(sockaddr_un::sun_path)] = {};

bool panel_enabled() { return g_panel_socket[0] != '\0' || g_port > 0; }

bool peer_is_self(int fd) {
  ucred peer{};
  socklen_t len = sizeof peer;
  return getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &len) == 0 && peer.uid == getuid();
}

int listen_tcp(const char* label, int port, int backlog, bool nonblock) {
  int flags = SOCK_STREAM | SOCK_CLOEXEC | (nonblock ? SOCK_NONBLOCK : 0);
  int ls = socket(AF_INET, flags, 0);
  int one = 1;
  if (ls >= 0) setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
  sockaddr_in sa{};
  sa.sin_family = AF_INET;
  sa.sin_port = htons(static_cast<uint16_t>(port));
  sa.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  if (ls < 0 || bind(ls, reinterpret_cast<sockaddr*>(&sa), sizeof sa) != 0 || listen(ls, backlog) != 0) {
    logf("ikernel: %s: cannot listen on 127.0.0.1:%d: errno %d", label, port, errno);
    if (ls >= 0) close(ls);
    return -1;
  }
  logf("ikernel: %s on 127.0.0.1:%d", label, port);
  return ls;
}

int listen_unix(const char* label, const char* path, int backlog, bool nonblock, int stale_tries) {
  sockaddr_un addr{};
  addr.sun_family = AF_UNIX;
  if (strlen(path) >= sizeof addr.sun_path) {
    logf("ikernel: %s: socket path is too long", label);
    return -1;
  }
  strcpy(addr.sun_path, path);
  auto bound = [&](int fd) { return bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof addr) == 0; };
  // A socket left by an ikernel that is gone is in the way; anything else at the path (a
  // file, a socket that answers) stays.
  struct stat st;
  auto stale = [&]() {
    if (lstat(path, &st) != 0 || !S_ISSOCK(st.st_mode)) return false;
    // Nonblocking: a listener whose backlog is full answers EAGAIN, and is not stale.
    for (int tries = 0; tries < stale_tries; ++tries) {
      int probe = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
      if (probe < 0) return false;
      const int r = connect(probe, reinterpret_cast<sockaddr*>(&addr), sizeof addr);
      const int err = errno;
      close(probe);
      if (r != 0 && err != EAGAIN && err != EINPROGRESS) return err == ECONNREFUSED;
      if (tries + 1 < stale_tries) usleep(50000);
    }
    return false;
  };
  // The socket it found stale is the one it removes: same device and inode.
  auto still_there = [&]() {
    struct stat now;
    return lstat(path, &now) == 0 && now.st_dev == st.st_dev && now.st_ino == st.st_ino;
  };
  // Two ikernels starting on the same path take turns from the stale check to listen(), so
  // neither removes the socket the other has just made. The lock file stays beside it.
  char lock_path[sizeof addr.sun_path + 8];
  snprintf(lock_path, sizeof lock_path, "%s.lock", path);
  const int lock = open(lock_path, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
  if (lock < 0 || flock(lock, LOCK_EX) != 0) {
    logf("ikernel: %s: cannot lock %s: errno %d", label, lock_path, errno);
    if (lock >= 0) close(lock);
    return -1;
  }
  int flags = SOCK_STREAM | SOCK_CLOEXEC | (nonblock ? SOCK_NONBLOCK : 0);
  int fd = socket(AF_UNIX, flags, 0);
  bool ok = fd >= 0 && bound(fd);
  if (fd >= 0 && !ok && errno == EADDRINUSE && stale() && still_there() && unlink(path) == 0) ok = bound(fd);
  ok = ok && listen(fd, backlog) == 0;
  const int listen_errno = errno;
  close(lock);  // closing it unlocks
  if (!ok) {
    logf("ikernel: %s: cannot listen on %s: errno %d", label, path, listen_errno);
    if (fd >= 0) close(fd);
    return -1;
  }
  logf("ikernel: %s on %s", label, path);
  return fd;
}

// A side link's private socket (the microphone's, the camera's, the haptics'): `name` beside
// the panel's socket, in the app's files (tiann/iDroid#144); empty when the panel has none.
std::string side_socket(const char* name) {
  if (!g_panel_socket[0]) return {};
  std::string dir(g_panel_socket);
  size_t slash = dir.rfind('/');
  return slash == std::string::npos ? std::string(name) : dir.substr(0, slash + 1) + name;
}

// A side link's listener: its private socket, or with none the TCP port `port` (shell boots).
int listen_side(const char* label, const char* name, int port, bool* is_unix) {
  std::string path = side_socket(name);
  *is_unix = !path.empty();
  if (*is_unix) return listen_unix(label, path.c_str(), 1, true, 1);
  return g_port > 0 ? listen_tcp(label, port, 1, true) : -1;
}

constexpr uint32_t kFrameMagic = 0x42464449;  // 'IDFB'
constexpr uint32_t kPowerMagic = 0x57504449;  // 'IDPW'
constexpr uint32_t kTouchMagic = 0x43544449;  // 'IDTC'
constexpr uint32_t kKeyMagic = 0x594b4449;    // 'IDKY'
constexpr uint32_t kTimeMagic = 0x4d544449;   // 'IDTM'
constexpr uint32_t kNoPicturesMagic = 0x504e4449;  // 'IDNP'
constexpr uint32_t kAccelMagic = 0x43414449;       // 'IDAC'
constexpr uint32_t kGyroMagic = 0x59474449;        // 'IDGY'

pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
pthread_cond_t g_cond = PTHREAD_COND_INITIALIZER;
uint32_t g_changes = 0;  // changed() calls (under g_lock)
uint32_t g_host_changes = 0;  // those of pictures the GPU's host shows itself (under g_lock)
std::atomic<bool (*)(Picture*)> g_scanout_lock{nullptr};
std::atomic<void (*)()> g_scanout_unlock{nullptr};
bool g_power = true;
// A client of the panel link: the app that shows the panel, a tool beside it (tools/panel.py).
struct PanelClient {
  int fd;
  bool gone = false;  // its connection ended (under g_lock)
  bool host_shown = true;  // it takes the pictures the GPU's host shows itself too (under g_lock)
};
std::atomic<InputSink> g_sink{nullptr};
std::atomic<MotionSink> g_motion_sink{nullptr};
std::atomic<bool> g_started{false};

bool write_all(int fd, const void* p, size_t n) {
  const uint8_t* b = static_cast<const uint8_t*>(p);
  while (n) {
    ssize_t w = send(fd, b, n, MSG_NOSIGNAL);
    if (w < 0 && errno == EINTR) continue;
    if (w <= 0) return false;
    b += w;
    n -= static_cast<size_t>(w);
  }
  return true;
}

// Reads the client's input until it closes the connection.
void* touch_main(void* arg) {
  PanelClient* client = static_cast<PanelClient*>(arg);
  const int fd = client->fd;
  uint8_t pkt[20];
  size_t have = 0;
  uint64_t at = 0;  // when the client's touches happened, as it last said
  while (true) {
    ssize_t r = recv(fd, pkt + have, sizeof pkt - have, 0);
    if (r < 0 && errno == EINTR) continue;
    if (r <= 0) break;
    have += static_cast<size_t>(r);
    if (have < sizeof pkt) continue;
    have = 0;
    uint32_t magic, w[4];
    memcpy(&magic, pkt, 4);
    memcpy(w, pkt + 4, 16);
    Input in{};
    in.source = fd;
    if (magic == kTouchMagic) {
      in.kind = Input::kTouch;
      in.a = w[0];
      in.b = w[1];
      memcpy(&in.x, &w[2], 4);
      memcpy(&in.y, &w[3], 4);
      in.time_ns = at;
    } else if (magic == kTimeMagic) {
      memcpy(&at, &w[0], 8);
      continue;
    } else if (magic == kKeyMagic) {
      in.kind = Input::kKey;
      in.a = w[0] << 16 | (w[1] & 0xffff);
      in.b = w[2];
    } else if (magic == kAccelMagic || magic == kGyroMagic) {
      Motion m{magic == kAccelMagic ? Motion::kAccelerometer : Motion::kGyro, 0, 0, 0};
      memcpy(&m.x, &w[0], 4);
      memcpy(&m.y, &w[1], 4);
      memcpy(&m.z, &w[2], 4);
      if (MotionSink sink = g_motion_sink.load()) sink(m);
      continue;
    } else if (magic == kNoPicturesMagic) {
      pthread_mutex_lock(&g_lock);
      client->host_shown = w[0] == 0;
      pthread_mutex_unlock(&g_lock);
      continue;
    } else {
      break;
    }
    if (InputSink sink = g_sink.load()) sink(in);
  }
  Input ended{};
  ended.kind = Input::kDisconnected;
  ended.source = fd;
  if (InputSink sink = g_sink.load()) sink(ended);
  pthread_mutex_lock(&g_lock);
  client->gone = true;
  pthread_cond_broadcast(&g_cond);
  pthread_mutex_unlock(&g_lock);
  return nullptr;
}

uint64_t now_ms() {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return static_cast<uint64_t>(ts.tv_sec) * 1000 + static_cast<uint64_t>(ts.tv_nsec) / 1000000;
}

// Reads the picture into `out` as RGBA. Returns a hash of it, or 0 if there is none.
uint64_t scan(std::vector<uint8_t>* out, uint32_t* width, uint32_t* height) {
  auto lock = g_scanout_lock.load();
  auto unlock = g_scanout_unlock.load();
  Picture p;
  if (!lock || !unlock || !lock(&p)) return 0;
  out->resize(static_cast<size_t>(p.width) * p.height * 4);
  uint8_t* d = out->data();
  constexpr uint64_t kPrime = 0x100000001b3ull;
  uint64_t h0 = 0xcbf29ce484222325ull ^ (static_cast<uint64_t>(p.width) << 32 | p.height);
  uint64_t h1 = 0x9e3779b97f4a7c15ull ^ h0;
  uint64_t h2 = 0xbf58476d1ce4e5b9ull ^ h1;
  uint64_t h3 = 0x94d049bb133111ebull ^ h2;
#ifdef __aarch64__
  const uint8x16_t kSwiz = {2, 1, 0, 3, 6, 5, 4, 7, 10, 9, 8, 11, 14, 13, 12, 15};
  const uint8x16_t kAlpha = {0, 0, 0, 0xff, 0, 0, 0, 0xff, 0, 0, 0, 0xff, 0, 0, 0, 0xff};
#endif
  for (uint32_t y = 0; y < p.height; ++y) {
    const uint8_t* s = p.pixels + y * p.bytes_per_row;
    if (p.rgba16f) {
      const auto* src = reinterpret_cast<const __fp16*>(s);
      for (uint32_t x = 0; x < p.width; ++x, src += 4, d += 4) {
        for (int c = 0; c < 3; ++c) {
          float v = src[c];
          d[c] = v > 0 ? (v >= 1 ? 255 : static_cast<uint8_t>(v * 255 + 0.5f)) : 0;
        }
        d[3] = 0xff;
        uint32_t px;
        memcpy(&px, d, 4);
        h0 = (h0 ^ px) * kPrime;
      }
      continue;
    }
    uint32_t x = 0;
#ifdef __aarch64__
    for (; x + 16 <= p.width; x += 16, s += 64, d += 64) {
      uint8x16_t v0 = vld1q_u8(s);
      uint8x16_t v1 = vld1q_u8(s + 16);
      uint8x16_t v2 = vld1q_u8(s + 32);
      uint8x16_t v3 = vld1q_u8(s + 48);
      vst1q_u8(d, vorrq_u8(vqtbl1q_u8(v0, kSwiz), kAlpha));
      vst1q_u8(d + 16, vorrq_u8(vqtbl1q_u8(v1, kSwiz), kAlpha));
      vst1q_u8(d + 32, vorrq_u8(vqtbl1q_u8(v2, kSwiz), kAlpha));
      vst1q_u8(d + 48, vorrq_u8(vqtbl1q_u8(v3, kSwiz), kAlpha));
      uint64x2_t q0 = veorq_u64(vreinterpretq_u64_u8(v0), vreinterpretq_u64_u8(v2));
      uint64x2_t q1 = veorq_u64(vreinterpretq_u64_u8(v1), vreinterpretq_u64_u8(v3));
      h0 = (h0 ^ vgetq_lane_u64(q0, 0)) * kPrime;
      h1 = (h1 ^ vgetq_lane_u64(q0, 1)) * kPrime;
      h2 = (h2 ^ vgetq_lane_u64(q1, 0)) * kPrime;
      h3 = (h3 ^ vgetq_lane_u64(q1, 1)) * kPrime;
    }
#endif
    for (; x < p.width; ++x, s += 4, d += 4) {
      uint32_t px;
      memcpy(&px, s, 4);
      h0 = (h0 ^ px) * kPrime;
      d[0] = s[2];
      d[1] = s[1];
      d[2] = s[0];
      d[3] = 0xff;
    }
  }
  unlock();
  *width = p.width;
  *height = p.height;
  uint64_t hash = h0 ^ (h1 * 0x9e3779b97f4a7c15ull) ^ (h2 * 0xbf58476d1ce4e5b9ull) ^ (h3 * 0x94d049bb133111ebull);
  return hash ? hash : 1;
}

// One client, on a thread of its own: it gets the picture as it is now, then every change of
// it. Each client's input goes to the one sink.
void* serve_client(void* arg) {
  PanelClient client{static_cast<int>(reinterpret_cast<intptr_t>(arg))};
  const int fd = client.fd;
  pthread_mutex_lock(&g_lock);
  uint32_t seen = g_changes - 1;  // the picture as it is counts as a change
  uint32_t seen_host = g_host_changes;
  pthread_mutex_unlock(&g_lock);
  pthread_t reader;
  create_host_thread(&reader, nullptr, touch_main, &client);
  std::vector<uint8_t> out;
  uint64_t sent_hash = 0, scanned_at = 0;
  int sent_power = -1;
  while (true) {
    uint32_t hdr[4] = {};
    pthread_mutex_lock(&g_lock);
    while (!client.gone && g_changes == seen && sent_power == g_power) pthread_cond_wait(&g_cond, &g_lock);
    bool gone = client.gone;
    bool power_changed = !gone && sent_power != g_power;
    if (power_changed) {
      sent_power = g_power;
      hdr[0] = kPowerMagic;
      hdr[1] = g_power;
      hdr[2] = static_cast<uint32_t>(g_refresh_hz);
    }
    pthread_mutex_unlock(&g_lock);
    if (gone) break;
    if (power_changed) {
      if (!write_all(fd, hdr, sizeof hdr)) break;
      continue;
    }
    // The picture changed. Not more often than the client can use.
    uint64_t now = now_ms(), gap = 1000 / kMaxFps;
    if (now - scanned_at < gap) usleep(static_cast<useconds_t>((gap - (now - scanned_at)) * 1000));
    pthread_mutex_lock(&g_lock);
    // Nothing to read for a client that takes none of the host's pictures, where every change
    // since was one of those.
    const bool skip = !client.host_shown && g_changes - seen == g_host_changes - seen_host;
    seen = g_changes;  // changes from here on are another picture
    seen_host = g_host_changes;
    pthread_mutex_unlock(&g_lock);
    if (skip) continue;
    scanned_at = now_ms();
    uint32_t w = 0, h = 0;
    uint64_t hash = scan(&out, &w, &h);
    if (!hash || hash == sent_hash) continue;  // nothing to show, or the same picture again
    sent_hash = hash;
    hdr[0] = kFrameMagic;
    hdr[1] = w;
    hdr[2] = h;
    hdr[3] = seen;
    if (!write_all(fd, hdr, sizeof hdr) || !write_all(fd, out.data(), out.size())) break;
  }
  shutdown(fd, SHUT_RDWR);
  pthread_join(reader, nullptr);
  close(fd);
  return nullptr;
}

// The listeners, for fork: a child does not serve the panel or the speaker and must not keep
// their ports. A copy left in a process after the one that served them ended answers a
// probe that no panel serves — the black screen an app opened at once after closing it
// showed, where boot took the copy for a running panel and skipped the boot.
std::mutex g_listen_fds_lock;
int g_listeners[8] = {-1, -1, -1, -1, -1, -1, -1, -1};  // the panel's, the speaker's (Unix and TCP), ...

void track_listener(int fd) {
  if (fd < 0) return;
  std::lock_guard<std::mutex> hold(g_listen_fds_lock);
  for (int& l : g_listeners)
    if (l < 0) {
      l = fd;
      return;
    }
}

// Closed under the lock: the number cannot be taken by another open first.
void close_listener(int fd) {
  if (fd < 0) return;
  std::lock_guard<std::mutex> hold(g_listen_fds_lock);
  for (int& l : g_listeners)
    if (l == fd) l = -1;
  close(fd);
}

void* listen_main(void*) {
  int ls_unix = g_panel_socket[0] ? listen_unix("panel link", g_panel_socket, 4, true, 1) : -1;
  int ls_tcp = g_port > 0 ? listen_tcp("panel link", g_port, 4, true) : -1;
  track_listener(ls_unix);
  track_listener(ls_tcp);
  if (ls_unix < 0 && ls_tcp < 0) return nullptr;
  auto accept_from = [&](int ls, bool is_unix) {
    while (true) {
      int fd = accept4(ls, nullptr, nullptr, SOCK_CLOEXEC);
      if (fd < 0) {
        if (errno == EINTR) continue;
        break;
      }
      if (is_unix) {
        if (!peer_is_self(fd)) {
          close(fd);
          continue;
        }
      } else {
        int one = 1;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
      }
      pthread_t thread;
      if (create_host_thread(&thread, nullptr, serve_client, reinterpret_cast<void*>(static_cast<intptr_t>(fd))) != 0) {
        close(fd);
        continue;
      }
      pthread_detach(thread);
    }
  };
  while (true) {
    pollfd fds[2] = {{ls_unix, POLLIN, 0}, {ls_tcp, POLLIN, 0}};
    if (poll(fds, 2, -1) < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (fds[0].revents & POLLIN) accept_from(ls_unix, true);
    if (fds[1].revents & POLLIN) accept_from(ls_tcp, false);
  }
  close_listener(ls_unix);
  close_listener(ls_tcp);
  return nullptr;
}

// ---- the battery ----

constexpr uint32_t kBatteryMagic = 0x54424449;  // 'IDBT'
std::mutex g_battery_fds_lock;
int g_battery_listener = -1;
int g_battery_client = -1;

bool valid_battery_report(const battery::Report& r) {
  return r.percent >= 0 && r.percent <= 100 &&
         r.status >= 1 && r.status <= battery::kStatusFull &&
         r.plugged >= 0 && (r.present == 0 || r.present == 1) &&
         r.temperature >= -2731 && r.temperature <= 2000 &&
         r.voltage >= 0 && r.voltage <= 100000 &&
         r.current >= -100000 && r.current <= 100000 &&
         r.charge >= -1 && r.cycles >= -1;
}

// The fuel gauge's readings, from one client at a time, for as long as the system runs.
void* battery_main(void*) {
  const int ls = g_battery_listener;
  while (true) {
    pollfd ready{ls, POLLIN, 0};
    if (poll(&ready, 1, -1) < 0) {
      if (errno == EINTR) continue;
      break;
    }
    int fd;
    {
      // The listener is nonblocking so fork only waits for the descriptor
      // to be recorded, never for a client to connect.
      std::lock_guard<std::mutex> hold(g_battery_fds_lock);
      fd = accept4(ls, nullptr, nullptr, SOCK_CLOEXEC);
      if (fd < 0) {
        if (errno == EINTR || errno == EAGAIN) continue;
        break;
      }
      g_battery_client = fd;
    }
    if (peer_is_self(fd)) {
      uint8_t record[4 + sizeof(battery::Report)];
      size_t have = 0;
      while (true) {
        ssize_t r = recv(fd, record + have, sizeof record - have, 0);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) break;
        have += static_cast<size_t>(r);
        if (have < sizeof record) continue;
        have = 0;
        uint32_t magic;
        memcpy(&magic, record, 4);
        if (magic != kBatteryMagic) break;
        battery::Report reading;
        memcpy(&reading, record + 4, sizeof reading);
        if (valid_battery_report(reading)) battery::report(reading);
      }
    }
    std::lock_guard<std::mutex> hold(g_battery_fds_lock);
    close(fd);
    g_battery_client = -1;
  }
  std::lock_guard<std::mutex> hold(g_battery_fds_lock);
  close(ls);
  g_battery_listener = -1;
  return nullptr;
}

// ---- Wi-Fi ----

constexpr uint32_t kWifiMagic = 0x46574449;  // 'IDWF'
std::mutex g_wifi_fds_lock;
int g_wifi_listener = -1;
int g_wifi_client = -1;

bool valid_wifi_report(const wifi::Report& r) {
  return (r.powered == 0 || r.powered == 1) &&
         (r.associated == 0 || r.associated == 1) &&
         r.ssid_len <= sizeof(r.ssid);
}

void* wifi_main(void*) {
  const int ls = g_wifi_listener;
  const uid_t uid = getuid();
  while (true) {
    pollfd ready{ls, POLLIN, 0};
    if (poll(&ready, 1, -1) < 0) {
      if (errno == EINTR) continue;
      break;
    }
    int fd;
    {
      std::lock_guard<std::mutex> hold(g_wifi_fds_lock);
      fd = accept4(ls, nullptr, nullptr, SOCK_CLOEXEC);
      if (fd < 0) {
        if (errno == EINTR || errno == EAGAIN) continue;
        break;
      }
      g_wifi_client = fd;
    }
    ucred peer{};
    socklen_t len = sizeof peer;
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &len) == 0 && peer.uid == uid) {
      uint8_t record[4 + sizeof(wifi::Report)];
      size_t have = 0;
      while (true) {
        ssize_t r = recv(fd, record + have, sizeof record - have, 0);
        if (r < 0 && errno == EINTR) continue;
        if (r <= 0) break;
        have += static_cast<size_t>(r);
        if (have < sizeof record) continue;
        have = 0;
        uint32_t magic;
        memcpy(&magic, record, 4);
        if (magic != kWifiMagic) break;
        wifi::Report reading;
        memcpy(&reading, record + 4, sizeof reading);
        if (valid_wifi_report(reading)) wifi::report(reading);
      }
    }
    std::lock_guard<std::mutex> hold(g_wifi_fds_lock);
    close(fd);
    g_wifi_client = -1;
  }
  std::lock_guard<std::mutex> hold(g_wifi_fds_lock);
  close(ls);
  g_wifi_listener = -1;
  return nullptr;
}

// ---- the speaker ----

constexpr uint32_t kAudioMagic = 0x55414449;  // 'IDAU'

// What the guest's driver writes to `in` (one record per write), out to the socket's
// client. Ends when the guest has closed the device.
void* audio_main(void* arg) {
  const int in = static_cast<int>(reinterpret_cast<intptr_t>(arg));
  int ls_unix = g_audio_socket[0] ? listen_unix("audio link", g_audio_socket, 1, true, 1) : -1;
  int ls_tcp = g_port > 0 ? listen_tcp("audio link", g_port + 1, 1, true) : -1;
  track_listener(ls_unix);
  track_listener(ls_tcp);
  uint32_t format[4] = {};      // the driver's first record; format[0] == 0: not seen yet
  size_t may_lag = 0;           // bytes a client may be behind before it loses cycles (200 ms)
  int client = -1;
  bool client_has_format = false;
  std::vector<uint8_t> out;     // what the client's socket has not taken yet
  std::vector<uint8_t> record(1 << 16);
  auto drop_client = [&] {
    if (client >= 0) close(client);
    client = -1;
    out.clear();
  };
  auto accept_audio = [&](int ls, bool is_unix) {
    int fd = accept4(ls, nullptr, nullptr, SOCK_CLOEXEC);
    if (fd < 0) return;
    if (is_unix && !peer_is_self(fd)) {
      close(fd);
      return;
    }
    drop_client();
    if (!is_unix) {
      int one = 1;
      setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
    }
    client = fd;
    client_has_format = false;
  };
  while (true) {
    if (client >= 0 && !client_has_format && format[0]) {
      const uint8_t* f = reinterpret_cast<const uint8_t*>(format);
      out.insert(out.end(), f, f + sizeof format);
      client_has_format = true;
    }
    while (client >= 0 && !out.empty()) {
      ssize_t w = send(client, out.data(), out.size(), MSG_NOSIGNAL | MSG_DONTWAIT);
      if (w > 0) {
        out.erase(out.begin(), out.begin() + w);
      } else if (w < 0 && errno == EINTR) {
        continue;
      } else {
        if (!(w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))) drop_client();
        break;
      }
    }
    pollfd fds[4] = {{in, POLLIN, 0},
                     {ls_unix, POLLIN, 0},
                     {ls_tcp, POLLIN, 0},
                     {client, static_cast<short>(POLLIN | (out.empty() ? 0 : POLLOUT)), 0}};
    if (poll(fds, 4, -1) < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (fds[3].revents & (POLLIN | POLLHUP | POLLERR)) {
      // A client sends nothing: this is its end of the connection closing.
      uint8_t byte;
      ssize_t r = recv(client, &byte, 1, MSG_DONTWAIT);
      if (r == 0 || (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) drop_client();
    }
    if (fds[1].revents & POLLIN) accept_audio(ls_unix, true);
    if (fds[2].revents & POLLIN) accept_audio(ls_tcp, false);
    if (fds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
      ssize_t r = recv(in, record.data(), record.size(), MSG_DONTWAIT);
      if (r == 0) break;  // closed by the guest
      if (r < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) continue;
        break;
      }
      if (!format[0]) {
        uint32_t f[4] = {};
        if (r == sizeof f) memcpy(f, record.data(), sizeof f);
        if (f[0] != kAudioMagic || !f[1] || !f[2] || !f[3]) {
          logf("ikernel: audio link: the device's first write is not a format");
          break;
        }
        memcpy(format, f, sizeof f);
        may_lag = static_cast<size_t>(f[1]) * f[2] * (f[3] / 8) / 5;
        logf("ikernel: speaker: %u Hz, %u channels, %u bits", f[1], f[2], f[3]);
      } else if (client >= 0 && client_has_format && out.size() <= may_lag) {
        out.insert(out.end(), record.data(), record.data() + r);
      }
    }
  }
  drop_client();
  close_listener(ls_unix);
  close_listener(ls_tcp);
  close(in);
  return nullptr;
}


// ---- the microphone ----

constexpr uint32_t kMicControl = 0x434D4449;  // 'IDMC'

// The socket's client (this device's microphone) to `in`, in records, while the guest has
// said it takes input; the guest's on/off records to the client. Ends when the guest has
// closed the device.
void* mic_main(void* arg) {
  const int in = static_cast<int>(reinterpret_cast<intptr_t>(arg));
  bool ls_unix = false;
  int ls = listen_side("mic link", "mic.sock", g_port + 2, &ls_unix);
  track_listener(ls);
  bool on = false;
  int client = -1;
  std::vector<uint8_t> out;      // control messages the client's socket has not taken yet
  std::vector<uint8_t> part;     // samples from the client, less than a record
  std::vector<uint8_t> buf(1 << 16);
  uint64_t lost = 0;             // records the guest had no room for
  auto tell = [&] {
    if (client < 0) return;
    const uint32_t m[2] = {kMicControl, on ? 1u : 0u};
    const uint8_t* b = reinterpret_cast<const uint8_t*>(m);
    out.insert(out.end(), b, b + sizeof m);
  };
  auto drop_client = [&] {
    if (client >= 0) close(client);
    client = -1;
    out.clear();
    part.clear();
  };
  while (true) {
    while (client >= 0 && !out.empty()) {
      ssize_t w = send(client, out.data(), out.size(), MSG_NOSIGNAL | MSG_DONTWAIT);
      if (w > 0) {
        out.erase(out.begin(), out.begin() + w);
      } else if (w < 0 && errno == EINTR) {
        continue;
      } else {
        if (!(w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))) drop_client();
        break;
      }
    }
    pollfd fds[3] = {{in, POLLIN, 0},
                     {ls, POLLIN, 0},
                     {client, static_cast<short>(POLLIN | (out.empty() ? 0 : POLLOUT)), 0}};
    if (poll(fds, 3, -1) < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (fds[1].revents & POLLIN) {
      int fd = accept4(ls, nullptr, nullptr, SOCK_CLOEXEC);
      if (fd >= 0 && ls_unix && !peer_is_self(fd)) {  // another app's connection
        close(fd);
        fd = -1;
      }
      if (fd >= 0) {  // the newcomer is the client
        drop_client();
        int one = 1;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        client = fd;
        tell();
        continue;  // its fds[2] is not this client's
      }
    }
    if (fds[2].revents & (POLLIN | POLLHUP | POLLERR)) {
      ssize_t r = recv(client, buf.data(), buf.size(), MSG_DONTWAIT);
      if (r == 0 || (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) {
        drop_client();
      } else if (r > 0 && on) {
        part.insert(part.end(), buf.data(), buf.data() + r);
        size_t done = 0;
        for (; part.size() - done >= kMicRecordBytes; done += kMicRecordBytes) {
          if (send(in, part.data() + done, kMicRecordBytes, MSG_NOSIGNAL | MSG_DONTWAIT) < 0 &&
              (errno == EAGAIN || errno == EWOULDBLOCK) && (lost++ & 1023) == 0)
            logf("ikernel: mic: the guest does not keep up (%llu records lost)", static_cast<unsigned long long>(lost));
        }
        part.erase(part.begin(), part.begin() + done);
      }
    }
    if (fds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
      uint8_t rec[16];
      ssize_t r = recv(in, rec, sizeof rec, MSG_DONTWAIT);
      if (r == 0) break;  // closed by the guest
      if (r < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) continue;
        break;
      }
      bool now = rec[0] != 0;
      if (now != on) {
        on = now;
        part.clear();
        logf("ikernel: mic: input %s%s", on ? "on" : "off", client < 0 && on ? " (no client yet)" : "");
        tell();
      }
    }
  }
  drop_client();
  close_listener(ls);
  close(in);
  return nullptr;
}

// ---- the camera ----

constexpr uint32_t kCameraControl = 0x43434449;  // 'IDCC'
constexpr uint32_t kCameraFrame = 0x46434449;    // 'IDCF'
constexpr uint32_t kCameraLens = 0x5a434449;     // 'IDCZ'
constexpr uint32_t kCameraRefused = 0x44434449;  // 'IDCD'
constexpr size_t kCameraHeader = 24;

// What the guest has asked of the camera: the record it writes to the device.
struct CameraAsk {
  bool on = false;
  uint32_t facing = 0, width = 640, height = 480, fps = 30;
};

// The socket's client (this device's camera) to `in`, frame by frame, while the guest has
// asked for frames; the guest's asks to the client. Ends when the guest has closed the device.
void* camera_main(void* arg) {
  const int in = static_cast<int>(reinterpret_cast<intptr_t>(arg));
  bool ls_unix = false;
  int ls = listen_side("camera link", "camera.sock", g_port + 3, &ls_unix);
  track_listener(ls);
  CameraAsk ask;
  float lens[3] = {1, -1, -1};  // zoom, focus point x, y (-1: none): the guest's last control record
  int client = -1;
  std::vector<uint8_t> out;    // control messages the client's socket has not taken yet
  std::vector<uint8_t> part;   // the client's frame so far, its header first
  std::vector<uint8_t> buf(1 << 16);
  uint64_t frames = 0, lost = 0;
  auto tell = [&] {
    if (client < 0) return;
    const uint32_t m[6] = {kCameraControl, ask.on ? 1u : 0u, ask.facing, ask.width, ask.height, ask.fps};
    const uint8_t* b = reinterpret_cast<const uint8_t*>(m);
    out.insert(out.end(), b, b + sizeof m);
  };
  auto tell_lens = [&] {
    if (client < 0) return;
    uint32_t m[6] = {kCameraLens, 0, 0, 0, 0, 0};
    memcpy(m + 1, lens, sizeof lens);
    const uint8_t* b = reinterpret_cast<const uint8_t*>(m);
    out.insert(out.end(), b, b + sizeof m);
  };
  auto drop_client = [&] {
    if (client >= 0) close(client);
    client = -1;
    out.clear();
    part.clear();
  };
  // A whole frame in `part` to the guest: its header, then its pixels in chunks. Records the
  // guest has no room for end the frame there.
  auto deliver = [&](size_t bytes) {
    if (send(in, part.data(), kCameraHeader, MSG_NOSIGNAL | MSG_DONTWAIT) < 0) {
      ++lost;
      return;
    }
    for (size_t off = 0; off < bytes; off += kCameraChunk) {
      size_t n = bytes - off < kCameraChunk ? bytes - off : kCameraChunk;
      if (send(in, part.data() + kCameraHeader + off, n, MSG_NOSIGNAL | MSG_DONTWAIT) < 0) {
        if ((lost++ & 63) == 0)
          logf("ikernel: camera: the guest does not keep up (%llu frames cut short)",
               static_cast<unsigned long long>(lost));
        return;
      }
    }
    if ((frames++ % 150) == 0) {  // about every five seconds: that frames flow, and what they show
      uint32_t w, h;
      memcpy(&w, part.data() + 4, 4);
      memcpy(&h, part.data() + 8, 4);
      uint64_t sum = 0;
      const uint8_t* y = part.data() + kCameraHeader;
      for (size_t i = 0; i < static_cast<size_t>(w) * h; i += 64) sum += y[i];
      size_t samples = (static_cast<size_t>(w) * h + 63) / 64;
      logf("ikernel: camera: frame %llu, %ux%u, mean luma %llu", static_cast<unsigned long long>(frames), w, h,
           static_cast<unsigned long long>(samples ? sum / samples : 0));
    }
  };
  while (true) {
    while (client >= 0 && !out.empty()) {
      ssize_t w = send(client, out.data(), out.size(), MSG_NOSIGNAL | MSG_DONTWAIT);
      if (w > 0) {
        out.erase(out.begin(), out.begin() + w);
      } else if (w < 0 && errno == EINTR) {
        continue;
      } else {
        if (!(w < 0 && (errno == EAGAIN || errno == EWOULDBLOCK))) drop_client();
        break;
      }
    }
    pollfd fds[3] = {{in, POLLIN, 0},
                     {ls, POLLIN, 0},
                     {client, static_cast<short>(POLLIN | (out.empty() ? 0 : POLLOUT)), 0}};
    if (poll(fds, 3, -1) < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (fds[1].revents & POLLIN) {
      int fd = accept4(ls, nullptr, nullptr, SOCK_CLOEXEC);
      if (fd >= 0 && ls_unix && !peer_is_self(fd)) {  // another app's connection
        close(fd);
        fd = -1;
      }
      if (fd >= 0) {  // the newcomer is the client
        drop_client();
        int one = 1;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        client = fd;
        tell();
        tell_lens();
        continue;  // its fds[2] is not this client's
      }
    }
    if (fds[2].revents & (POLLIN | POLLHUP | POLLERR)) {
      ssize_t r = recv(client, buf.data(), buf.size(), MSG_DONTWAIT);
      if (r == 0 || (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) {
        drop_client();
      } else if (r > 0) {
        part.insert(part.end(), buf.data(), buf.data() + r);
        while (part.size() >= kCameraHeader) {
          uint32_t h[4];
          memcpy(h, part.data(), sizeof h);
          if (h[0] == kCameraRefused) {  // the camera cannot be had: the guest is told, as is
            logf("ikernel: camera: the client has no camera (%s)", h[1] == 1 ? "no permission" : "no such camera");
            if (send(in, part.data(), kCameraHeader, MSG_NOSIGNAL | MSG_DONTWAIT) < 0) ++lost;
            part.erase(part.begin(), part.begin() + kCameraHeader);
            continue;
          }
          if (h[0] != kCameraFrame || (h[3] & 0xff) != kCameraNV12 || h[1] == 0 || h[2] == 0 || h[1] > kCameraMaxSide ||
              h[2] > kCameraMaxSide || (h[1] | h[2]) & 1) {
            logf("ikernel: camera: bad frame header from the client (%08x %u %u %u)", h[0], h[1], h[2], h[3]);
            drop_client();
            break;
          }
          size_t bytes = static_cast<size_t>(h[1]) * h[2] * 3 / 2;
          if (part.size() < kCameraHeader + bytes) break;
          if (ask.on) deliver(bytes);
          part.erase(part.begin(), part.begin() + kCameraHeader + bytes);
        }
      }
    }
    if (fds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
      uint8_t rec[16];
      ssize_t r = recv(in, rec, sizeof rec, MSG_DONTWAIT);
      if (r == 0) break;  // closed by the guest
      if (r < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) continue;
        break;
      }
      if (r == 16 && rec[0] == 2) {  // a control record: zoom and focus point
        float now[3];
        memcpy(now, rec + 4, sizeof now);
        if (!(now[0] >= 1 && now[0] <= 100)) now[0] = 1;  // also NaN
        for (int i = 1; i < 3; ++i)
          if (!(now[i] >= 0 && now[i] <= 1)) now[i] = -1;
        if (memcmp(now, lens, sizeof now) != 0) {
          memcpy(lens, now, sizeof now);
          tell_lens();
        }
        continue;
      }
      if (r < 8) continue;
      CameraAsk now;
      now.on = rec[0] != 0;
      now.facing = rec[1] ? 1 : 0;
      uint16_t w, h, fps;
      memcpy(&w, rec + 2, 2);
      memcpy(&h, rec + 4, 2);
      memcpy(&fps, rec + 6, 2);
      if (w && h && w <= kCameraMaxSide && h <= kCameraMaxSide && !((w | h) & 1)) {
        now.width = w;
        now.height = h;
      }
      if (fps >= 1 && fps <= 60) now.fps = fps;
      if (now.on != ask.on || now.facing != ask.facing || now.width != ask.width || now.height != ask.height ||
          now.fps != ask.fps) {
        ask = now;
        logf("ikernel: camera: %s, %s, %ux%u at %u fps%s", ask.on ? "on" : "off", ask.facing ? "front" : "back",
             ask.width, ask.height, ask.fps, client < 0 && ask.on ? " (no client yet)" : "");
        tell();
      }
    }
  }
  if (ask.on && client >= 0) {  // the guest went without saying off: the client stops too
    ask.on = false;
    tell();
    send(client, out.data(), out.size(), MSG_NOSIGNAL | MSG_DONTWAIT);
  }
  drop_client();
  close_listener(ls);
  close(in);
  return nullptr;
}

// ---- the vibrator ----

// The guest's records from `in` to the socket's client, as they come. Ends when the guest has
// closed the device.
void* haptic_main(void* arg) {
  const int in = static_cast<int>(reinterpret_cast<intptr_t>(arg));
  bool ls_unix = false;
  int ls = listen_side("haptic link", "haptic.sock", g_port + 4, &ls_unix);
  track_listener(ls);
  int client = -1;
  uint64_t records = 0;
  while (true) {
    pollfd fds[3] = {{in, POLLIN, 0}, {ls, POLLIN, 0}, {client, POLLIN, 0}};
    if (poll(fds, 3, -1) < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (fds[1].revents & POLLIN) {
      int fd = accept4(ls, nullptr, nullptr, SOCK_CLOEXEC);
      if (fd >= 0 && ls_unix && !peer_is_self(fd)) {  // another app's connection
        close(fd);
        fd = -1;
      }
      if (fd >= 0) {  // the newcomer is the client
        if (client >= 0) close(client);
        int one = 1;
        setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
        client = fd;
        continue;  // its fds[2] is not this client's
      }
    }
    if (client >= 0 && (fds[2].revents & (POLLIN | POLLHUP | POLLERR))) {
      uint8_t junk[64];
      ssize_t r = recv(client, junk, sizeof junk, MSG_DONTWAIT);  // it says nothing; this is its end
      if (r == 0 || (r < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) {
        close(client);
        client = -1;
      }
    }
    if (fds[0].revents & (POLLIN | POLLHUP | POLLERR)) {
      uint32_t rec[4];
      ssize_t r = recv(in, rec, sizeof rec, MSG_DONTWAIT);
      if (r == 0) break;  // closed by the guest
      if (r < 0) {
        if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) continue;
        break;
      }
      if (r != sizeof rec || rec[0] != kHapticMagic) continue;
      if (records++ == 0) logf("ikernel: haptic: first record (%u ms, strength %u)%s", rec[1], rec[2],
                               client < 0 ? " (no client yet)" : "");
      if (client >= 0 && send(client, rec, sizeof rec, MSG_NOSIGNAL | MSG_DONTWAIT) < 0 &&
          errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
        close(client);
        client = -1;
      }
    }
  }
  if (client >= 0) close(client);
  close_listener(ls);
  close(in);
  return nullptr;
}

}  // namespace

int audio_open(bool cloexec) {
  // Records, so that a write is taken whole or not at all.
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) != 0) return -1;
  fcntl(pair[1], F_SETFL, fcntl(pair[1], F_GETFL) | O_NONBLOCK);
  if (!cloexec) fcntl(pair[1], F_SETFD, 0);
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  int e = create_host_thread(&t, &attr, audio_main, reinterpret_cast<void*>(static_cast<intptr_t>(pair[0])));
  pthread_attr_destroy(&attr);
  if (e != 0) {
    close(pair[0]);
    close(pair[1]);
    errno = e;
    return -1;
  }
  return pair[1];
}

int mic_open(bool cloexec) {
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) != 0) return -1;
  fcntl(pair[0], F_SETFL, fcntl(pair[0], F_GETFL) | O_NONBLOCK);
  fcntl(pair[1], F_SETFL, fcntl(pair[1], F_GETFL) | O_NONBLOCK);
  // Room for about 200 ms of records on the guest's side: more is late, not kept.
  int room = static_cast<int>(20 * (kMicRecordBytes + 256));
  setsockopt(pair[1], SOL_SOCKET, SO_RCVBUF, &room, sizeof room);
  setsockopt(pair[0], SOL_SOCKET, SO_SNDBUF, &room, sizeof room);
  if (!cloexec) fcntl(pair[1], F_SETFD, 0);
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  int e = create_host_thread(&t, &attr, mic_main, reinterpret_cast<void*>(static_cast<intptr_t>(pair[0])));
  pthread_attr_destroy(&attr);
  if (e != 0) {
    close(pair[0]);
    close(pair[1]);
    errno = e;
    return -1;
  }
  return pair[1];
}

int camera_open(bool cloexec) {
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) != 0) return -1;
  fcntl(pair[0], F_SETFL, fcntl(pair[0], F_GETFL) | O_NONBLOCK);
  fcntl(pair[1], F_SETFL, fcntl(pair[1], F_GETFL) | O_NONBLOCK);
  // Room for about two 640x480 frames on the guest's side: more is late, not kept.
  int room = static_cast<int>(2 * (640 * 480 * 3 / 2 + 64 * 256));
  setsockopt(pair[1], SOL_SOCKET, SO_RCVBUF, &room, sizeof room);
  setsockopt(pair[0], SOL_SOCKET, SO_SNDBUF, &room, sizeof room);
  if (!cloexec) fcntl(pair[1], F_SETFD, 0);
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  int e = create_host_thread(&t, &attr, camera_main, reinterpret_cast<void*>(static_cast<intptr_t>(pair[0])));
  pthread_attr_destroy(&attr);
  if (e != 0) {
    close(pair[0]);
    close(pair[1]);
    errno = e;
    return -1;
  }
  return pair[1];
}

int haptic_open(bool cloexec) {
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) != 0) return -1;
  fcntl(pair[1], F_SETFL, fcntl(pair[1], F_GETFL) | O_NONBLOCK);
  if (!cloexec) fcntl(pair[1], F_SETFD, 0);
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  int e = create_host_thread(&t, &attr, haptic_main, reinterpret_cast<void*>(static_cast<intptr_t>(pair[0])));
  pthread_attr_destroy(&attr);
  if (e != 0) {
    close(pair[0]);
    close(pair[1]);
    errno = e;
    return -1;
  }
  return pair[1];
}

bool set_panel_socket(const char* path) {
  if (!path || strlen(path) >= sizeof g_panel_socket) {
    logf("ikernel: panel link: socket path is too long");
    return false;
  }
  strcpy(g_panel_socket, path);
  return true;
}

bool set_audio_socket(const char* path) {
  if (!path || strlen(path) >= sizeof g_audio_socket) {
    logf("ikernel: audio link: socket path is too long");
    return false;
  }
  strcpy(g_audio_socket, path);
  return true;
}

void start() {
  if (!panel_enabled() || g_started.exchange(true)) return;
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  create_host_thread(&t, &attr, listen_main, nullptr);
  pthread_attr_destroy(&attr);
}

bool serve_battery(const char* path) {
  // The app kills the last system just before it boots this one, so a socket that answers
  // gets a second to stop (20 * 50 ms).
  int fd = listen_unix("battery link", path, 1, true, 20);
  if (fd < 0) return false;
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  g_battery_listener = fd;
  int err = create_host_thread(&t, &attr, battery_main, nullptr);
  pthread_attr_destroy(&attr);
  if (err != 0) {
    logf("ikernel: battery link: cannot start listener: errno %d", err);
    close(fd);
    g_battery_listener = -1;
    unlink(path);
    return false;
  }
  return true;
}

void battery_before_fork() { g_battery_fds_lock.lock(); }

void battery_after_fork(bool child) {
  if (child) {
    if (g_battery_client >= 0) close(g_battery_client);
    if (g_battery_listener >= 0) close(g_battery_listener);
    g_battery_client = g_battery_listener = -1;
  }
  g_battery_fds_lock.unlock();
}

void listen_before_fork() { g_listen_fds_lock.lock(); }

void listen_after_fork(bool child) {
  if (child) {
    for (int& l : g_listeners) {
      if (l >= 0) close(l);
      l = -1;
    }
  }
  g_listen_fds_lock.unlock();
}

bool serve_wifi(const char* path) {
  sockaddr_un addr{};
  addr.sun_family = AF_UNIX;
  if (strlen(path) >= sizeof addr.sun_path) {
    logf("ikernel: wifi link: socket path is too long");
    return false;
  }
  strcpy(addr.sun_path, path);
  auto bound = [&](int fd) { return bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof addr) == 0; };
  struct stat st;
  auto stale = [&]() {
    if (lstat(path, &st) != 0 || !S_ISSOCK(st.st_mode)) return false;
    for (int tries = 0; tries < 20; ++tries) {
      int probe = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
      if (probe < 0) return false;
      const int r = connect(probe, reinterpret_cast<sockaddr*>(&addr), sizeof addr);
      const int err = errno;
      close(probe);
      if (r != 0 && err != EAGAIN && err != EINPROGRESS) return err == ECONNREFUSED;
      usleep(50000);
    }
    return false;
  };
  auto still_there = [&]() {
    struct stat now;
    return lstat(path, &now) == 0 && now.st_dev == st.st_dev && now.st_ino == st.st_ino;
  };
  char lock_path[sizeof addr.sun_path + 8];
  snprintf(lock_path, sizeof lock_path, "%s.lock", path);
  const int lock = open(lock_path, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
  if (lock < 0 || flock(lock, LOCK_EX) != 0) {
    logf("ikernel: wifi link: cannot lock %s: errno %d", lock_path, errno);
    if (lock >= 0) close(lock);
    return false;
  }
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
  bool ok = fd >= 0 && bound(fd);
  if (fd >= 0 && !ok && errno == EADDRINUSE && stale() && still_there() && unlink(path) == 0) ok = bound(fd);
  ok = ok && listen(fd, 1) == 0;
  const int listen_errno = errno;
  close(lock);
  if (!ok) {
    logf("ikernel: wifi link: cannot listen on %s: errno %d", path, listen_errno);
    if (fd >= 0) close(fd);
    return false;
  }
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  g_wifi_listener = fd;
  int err = create_host_thread(&t, &attr, wifi_main, nullptr);
  pthread_attr_destroy(&attr);
  if (err != 0) {
    logf("ikernel: wifi link: cannot start listener: errno %d", err);
    close(fd);
    g_wifi_listener = -1;
    unlink(path);
    return false;
  }
  return true;
}

void wifi_before_fork() { g_wifi_fds_lock.lock(); }

void wifi_after_fork(bool child) {
  if (child) {
    if (g_wifi_client >= 0) close(g_wifi_client);
    if (g_wifi_listener >= 0) close(g_wifi_listener);
    g_wifi_client = g_wifi_listener = -1;
  }
  g_wifi_fds_lock.unlock();
}

void set_input_sink(InputSink sink) { g_sink.store(sink); }
void set_motion_sink(MotionSink sink) { g_motion_sink.store(sink); }

void power(bool on) {
  pthread_mutex_lock(&g_lock);
  g_power = on;
  pthread_cond_broadcast(&g_cond);
  pthread_mutex_unlock(&g_lock);
}

void set_scanout(bool (*lock)(Picture*), void (*unlock)()) {
  g_scanout_lock.store(lock);
  g_scanout_unlock.store(unlock);
}

void changed(bool shown_by_host) {
  if (!panel_enabled()) return;
  start();
  pthread_mutex_lock(&g_lock);
  ++g_changes;
  if (shown_by_host) ++g_host_changes;
  pthread_cond_broadcast(&g_cond);
  pthread_mutex_unlock(&g_lock);
}

}  // namespace idroid::hostlink
