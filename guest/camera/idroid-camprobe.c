// SPDX-License-Identifier: GPL-3.0-or-later

// The camera link's probe (docs/camera.md): proves that this device's camera reaches iOS's
// side, before anything of iOS's own camera stack is made to read it.
//
// Run by launchd at every boot (tools/fwprep/launchd.go), it does nothing and exits unless
// kRequest exists. Then it removes kRequest, opens /dev/idroid-camera (kernel/hostlink.h),
// asks for the camera that kRequest names ("front" in it: the front one; the back one
// otherwise) at 640x480, 30 frames a second, takes frames for kSeconds, and writes:
//   kResult: one line per frame received whole (sequence, size, sensor time, mean luma),
//            then a summary line;
//   kPicture: the last whole frame's luma, as a binary PGM (P5).
// Covering the lens shows as the mean luma falling. Both files are in the root's
// /private/var/idroid, which the app's files directory holds:
//   adb shell run-as dev.idroid.panel touch files/root/private/var/idroid/camera-probe
//   (open iDroid, wait for the Home Screen)
//   adb shell run-as dev.idroid.panel cat files/root/private/var/idroid/camera-probe.txt
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static const char kRequest[] = "/private/var/idroid/camera-probe";
static const char kResult[] = "/private/var/idroid/camera-probe.txt";
static const char kPicture[] = "/private/var/idroid/camera-probe.pgm";
static const char kDevice[] = "/dev/idroid-camera";
static const uint32_t kFrameMagic = 0x46434449;  // 'IDCF'
static const uint32_t kChunk = 32768;            // kCameraChunk
static const int kSeconds = 10;
static const uint16_t kWidth = 640, kHeight = 480, kFps = 30;

static double now(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec + ts.tv_nsec / 1e9;
}

static int ask(int dev, int on, int front) {
  uint8_t rec[8] = {(uint8_t)on, (uint8_t)front};
  memcpy(rec + 2, &kWidth, 2);
  memcpy(rec + 4, &kHeight, 2);
  memcpy(rec + 6, &kFps, 2);
  return write(dev, rec, sizeof rec) == sizeof rec ? 0 : -1;
}

int main(void) {
  char want[64] = {0};
  FILE* req = fopen(kRequest, "r");
  if (!req) return 0;  // not asked: the usual boot
  size_t got_req = fread(want, 1, sizeof want - 1, req);
  want[got_req] = 0;
  fclose(req);
  unlink(kRequest);
  int front = strstr(want, "front") != NULL;

  FILE* out = fopen(kResult, "w");
  if (!out) return 1;
  int dev = open(kDevice, O_RDWR);
  if (dev < 0) {
    fprintf(out, "cannot open %s: errno %d\n", kDevice, errno);
    fclose(out);
    return 1;
  }
  if (ask(dev, 1, front) != 0) {
    fprintf(out, "cannot ask for the camera: errno %d\n", errno);
    fclose(out);
    return 1;
  }
  fprintf(out, "asked: %s camera, %ux%u at %u fps, for %d s\n", front ? "front" : "back", kWidth, kHeight, kFps,
          kSeconds);
  fflush(out);

  uint8_t* rec = malloc(kChunk);
  uint8_t* frame = NULL;
  size_t frame_cap = 0, have = 0, need = 0;
  uint32_t w = 0, h = 0;
  uint64_t ts = 0, first_ts = 0, last_ts = 0;
  unsigned whole = 0, cut = 0;
  int in_frame = 0;
  const double end = now() + kSeconds;
  while (now() < end) {
    struct pollfd p = {dev, POLLIN, 0};
    int left = (int)((end - now()) * 1000);
    if (left <= 0 || poll(&p, 1, left) <= 0) continue;
    ssize_t r = read(dev, rec, kChunk);
    if (r < 0) {
      if (errno == EAGAIN || errno == EINTR) continue;
      fprintf(out, "read: errno %d\n", errno);
      break;
    }
    uint32_t magic = 0;
    if (r == 24) memcpy(&magic, rec, 4);
    if (r == 24 && magic == kFrameMagic) {  // a new frame; one not whole before it was cut short
      if (in_frame) ++cut;
      memcpy(&w, rec + 4, 4);
      memcpy(&h, rec + 8, 4);
      memcpy(&ts, rec + 16, 8);
      need = (size_t)w * h * 3 / 2;
      if (need > frame_cap) {
        free(frame);
        frame = malloc(need);
        frame_cap = frame ? need : 0;
      }
      have = 0;
      in_frame = frame != NULL;
      continue;
    }
    if (!in_frame) continue;
    if (have + (size_t)r > need) {  // not this frame's
      in_frame = 0;
      ++cut;
      continue;
    }
    memcpy(frame + have, rec, (size_t)r);
    have += (size_t)r;
    if (have < need) continue;
    in_frame = 0;
    ++whole;
    if (!first_ts) first_ts = ts;
    last_ts = ts;
    uint64_t sum = 0;
    for (size_t i = 0; i < (size_t)w * h; ++i) sum += frame[i];
    fprintf(out, "frame %u %ux%u t=%llu luma=%llu\n", whole, w, h, (unsigned long long)ts,
            (unsigned long long)(sum / ((uint64_t)w * h)));
  }
  ask(dev, 0, front);
  close(dev);

  double span = whole > 1 ? (last_ts - first_ts) / 1e9 : 0;
  fprintf(out, "summary: %u frames whole, %u cut short, %.1f fps by the sensor's clock\n", whole, cut,
          span > 0 ? (whole - 1) / span : 0.0);
  fclose(out);
  if (whole && frame) {
    FILE* pgm = fopen(kPicture, "wb");
    if (pgm) {
      fprintf(pgm, "P5\n%u %u\n255\n", w, h);
      fwrite(frame, 1, (size_t)w * h, pgm);
      fclose(pgm);
    }
  }
  free(frame);
  free(rec);
  return 0;
}
