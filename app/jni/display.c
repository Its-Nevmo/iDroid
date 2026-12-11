// SPDX-License-Identifier: GPL-3.0-or-later

// The app's end of the display link (kernel/display_link.h): the panel's pictures arrive as
// AHardwareBuffers the GPU drew into, and each becomes the buffer of a layer over the panel's
// view (a child of its surface), which SurfaceFlinger composes or scans out as it is. Nothing
// is copied: not into this process, not into a bitmap.
//
// Java (DisplayLink) says what the layer lies on and where; a thread here serves the link.
#include <android/choreographer.h>
#include <android/hardware_buffer.h>
#include <android/looper.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <sys/un.h>
#include <unistd.h>

#include "../../kernel/display_link.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "iDroid", __VA_ARGS__)

enum { kBuffers = 16 };
struct Buffer {
  uint64_t id;
  AHardwareBuffer* buffer;
  uint32_t width, height;
};

// The layer, held by the surface it lies on and by each transaction whose end is yet to come
// (ASurfaceControl_acquire is Android 12's; this runs from 10).
struct Layer {
  ASurfaceControl* control;
  int holds;  // guarded by g_lock
};

static void layer_drop(struct Layer* layer) {  // g_lock held
  if (--layer->holds) return;
  ASurfaceControl_release(layer->control);
  free(layer);
}

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
// Guarded by g_lock.
static ANativeWindow* g_window;
static struct Layer* g_layer;
static int g_left, g_top, g_width, g_height;  // the panel's rectangle on the surface
static int g_shown = 1;                       // the panel is on
static float g_alpha = 0;                     // how much the layer shows (Java's boot animation is under it)
static int64_t g_frames;                      // frames the host has sent, all told
static int g_client = -1;                     // the host's connection
static uint32_t g_generation;                 // of g_client
static int g_on_screen;                       // a frame of this client's is the layer's buffer
static uint32_t g_on_screen_seq;
static uint32_t g_frame_width, g_frame_height;  // of the frame on the screen
static int g_size_changed;                     // the frames' size is not the one last told
static struct Buffer g_buffers[kBuffers];
static int g_started;
static float g_rate;      // the pictures a second the layer gets at most (0: not said)
static float g_rate_set;  // what the layer was last told
static int g_wait_release;  // wait for a release fence here, not in the host's GPU (a switch)

// The layer's frame rate goes with the next transaction where it changed (g_lock held).
// Prefer Android 12's ASurfaceTransaction_setFrameRateWithChangeStrategy so the panel holds
// iOS's rate (e.g. 120 Hz) even when the picture stands still; fall back to Android 11's call.
// The app's DisplayLink, told when the pictures' size changes (the panel lays out by it, and
// under hardware rendering its frames never reach the view's bitmap to say it themselves).
static JavaVM* g_vm;
static jclass g_display_link;
static jmethodID g_on_frame_size;

static void set_rate(ASurfaceTransaction* t) {
  static void (*set_strategy)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t, int8_t);
  static void (*set_compat)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t);
  static int looked;
  if (!looked) {
    looked = 1;
    set_strategy = (void (*)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t, int8_t))
        dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setFrameRateWithChangeStrategy");
    set_compat = (void (*)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t))
        dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setFrameRate");
  }
  if (!g_layer || g_rate == g_rate_set) return;
  if (set_strategy) {
    set_strategy(t, g_layer->control, g_rate, 0 /* ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT */,
                 1 /* ANATIVEWINDOW_CHANGE_FRAME_RATE_ALWAYS */);
    g_rate_set = g_rate;
  } else if (set_compat) {
    set_compat(t, g_layer->control, g_rate, 0 /* ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT */);
    g_rate_set = g_rate;
  }
}

// The frame `seq` is off the screen, or will be once `fence` (where >= 0; the caller keeps
// its own) signals: the host's queue takes the buffer back at once and the GPU waits for the
// fence, so no thread here waits for it.
static void send_released_fenced(int fd, uint32_t seq, int fence) {
  struct DisplayPacket p = {kDisplayReleased, seq, fence >= 0 ? 1u : 0u, 0, 0};
  struct iovec iov = {&p, sizeof p};
  struct msghdr msg = {0};
  msg.msg_iov = &iov;
  msg.msg_iovlen = 1;
  char control[CMSG_SPACE(sizeof(int))];
  if (fence >= 0) {
    memset(control, 0, sizeof control);
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    struct cmsghdr* c = CMSG_FIRSTHDR(&msg);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(c), &fence, sizeof fence);
  }
  sendmsg(fd, &msg, MSG_NOSIGNAL);
}

static void send_released(int fd, uint32_t seq) { send_released_fenced(fd, seq, -1); }

static void send_showing(void) {  // g_lock held
  if (g_client < 0) return;
  struct DisplayPacket p = {kDisplayShowing, g_layer != NULL, 0, 0, 0};
  send(g_client, &p, sizeof p, MSG_NOSIGNAL);
}

// A transaction's end: the frame it replaced is off the screen once its release fence
// signals. The context is the frame replaced.
struct Shown {
  uint32_t generation;
  uint32_t replaced_seq;
  int replaced;
  struct Layer* layer;  // held
};

// For the log: frames given to the layer, and those SurfaceFlinger latched at a vsync of their
// own (two latched at the same vsync: the first was never on the screen). Guarded by g_lock.
static int64_t g_stats_since_ns, g_stats_last_latch;
static uint32_t g_stats_given, g_stats_latched, g_stats_replaced, g_stats_paced;

static int64_t now_ns(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000000000 + ts.tv_nsec;
}

// Once every few seconds while frames come: what the screen got (g_lock held).
static void stats_note(int64_t latch) {
  ++g_stats_given;
  if (latch > 0 && latch != g_stats_last_latch) ++g_stats_latched;
  else if (latch > 0) ++g_stats_replaced;
  if (latch > 0) g_stats_last_latch = latch;
  const int64_t now = now_ns();
  if (!g_stats_since_ns) g_stats_since_ns = now;
  const double seconds = (now - g_stats_since_ns) / 1e9;
  if (seconds < 5) return;
  LOGI("display link: %u frames in %.2f s, %u latched at a vsync of their own (%.1f a second), %u replaced "
       "before they showed, %u moved to the next vsync; layer asks for %.0f Hz",
       g_stats_given, seconds, g_stats_latched, g_stats_latched / seconds, g_stats_replaced, g_stats_paced, g_rate);
  g_stats_since_ns = now;
  g_stats_given = g_stats_latched = g_stats_replaced = g_stats_paced = 0;
}

static void on_complete(void* context, ASurfaceTransactionStats* stats) {
  struct Shown* shown = context;
  int fence = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, shown->layer->control);
  const int64_t latch = ASurfaceTransactionStats_getLatchTime(stats);
  pthread_mutex_lock(&g_lock);
  if (shown->replaced && shown->generation == g_generation && g_client >= 0) {
    if (g_wait_release && fence >= 0) {  // files/guest-off "display-fence": as before
      struct pollfd p = {fence, POLLIN, 0};
      pthread_mutex_unlock(&g_lock);
      poll(&p, 1, 1000);
      pthread_mutex_lock(&g_lock);
      close(fence);
      fence = -1;
      if (shown->generation == g_generation && g_client >= 0) send_released(g_client, shown->replaced_seq);
    } else {
      send_released_fenced(g_client, shown->replaced_seq, fence);
    }
  }
  if (fence >= 0) close(fence);
  if (shown->generation == g_generation) stats_note(latch);
  layer_drop(shown->layer);
  pthread_mutex_unlock(&g_lock);
  free(shown);
}

// ---- pacing ----
//
// iOS draws to a beat of its own (Core Animation's heartbeat, a timer), not to this screen's
// vsync, and its frames come whenever the GPU has finished one: two can land before the same
// vsync, the first never shown, and the next vsync then has none. Each frame is placed instead
// on a vsync of its own, the earliest whose deadline it can still make after the one the frame
// before took (Android 13's frame timelines, from a Choreographer on a thread here, asked for
// only while frames come). No frame waits more than a vsync for it; with frames faster than
// the screen they go as they come. Off: "display-pace" in files/guest-off.

struct AChoreographerFrameCallbackData;  // (its calls are Android 13's: looked up)
typedef int64_t (*FrameNanos)(const struct AChoreographerFrameCallbackData*, size_t);
static struct {
  void (*post)(AChoreographer*, void (*)(const struct AChoreographerFrameCallbackData*, void*), void*);
  size_t (*length)(const struct AChoreographerFrameCallbackData*);
  int64_t (*vsync_id)(const struct AChoreographerFrameCallbackData*, size_t);
  FrameNanos present, deadline;
  void (*set_timeline)(ASurfaceTransaction*, int64_t);
  void (*set_desired)(ASurfaceTransaction*, int64_t);
} g_pace_api;
static int g_pace = 1;  // the switch (Java)
enum { kTimelines = 8 };
// Guarded by g_lock: the last vsync's timelines, the time a frame last came, the expected
// present time the last paced frame took, and whether the pacing thread has a callback asked.
static int64_t g_tl_id[kTimelines], g_tl_present[kTimelines], g_tl_deadline[kTimelines];
static int g_tl_count;
static int64_t g_tl_at, g_last_frame_at, g_last_present;
static int g_vsync_asked;
static ALooper* g_pace_looper;

static void on_vsync(const struct AChoreographerFrameCallbackData* data, void* unused) {
  (void)unused;
  pthread_mutex_lock(&g_lock);
  size_t n = g_pace_api.length(data);
  if (n > kTimelines) n = kTimelines;
  for (size_t i = 0; i < n; ++i) {
    g_tl_id[i] = g_pace_api.vsync_id(data, i);
    g_tl_present[i] = g_pace_api.present(data, i);
    g_tl_deadline[i] = g_pace_api.deadline(data, i);
  }
  g_tl_count = (int)n;
  g_tl_at = now_ns();
  // Again at the next vsync while frames come (a quarter of a second after the last, no more).
  const int again = g_pace && g_tl_at - g_last_frame_at < 250000000;
  g_vsync_asked = again;
  pthread_mutex_unlock(&g_lock);
  if (again) g_pace_api.post(AChoreographer_getInstance(), on_vsync, NULL);
}

static void* pace_main(void* unused) {
  (void)unused;
  ALooper* looper = ALooper_prepare(0);
  ALooper_acquire(looper);
  AChoreographer* ch = AChoreographer_getInstance();
  pthread_mutex_lock(&g_lock);
  g_pace_looper = looper;
  pthread_mutex_unlock(&g_lock);
  for (;;) {
    ALooper_pollOnce(-1, NULL, NULL, NULL);  // a vsync, or a frame's wake
    pthread_mutex_lock(&g_lock);
    const int ask = g_pace && !g_vsync_asked && now_ns() - g_last_frame_at < 250000000;
    if (ask) g_vsync_asked = 1;
    pthread_mutex_unlock(&g_lock);
    if (ask && ch) g_pace_api.post(ch, on_vsync, NULL);
  }
  return NULL;
}

// Once: the calls (Android 13) and the thread. Whether pacing can be.
static int pace_ready(void) {
  static int ready = -1;
  if (ready >= 0) return ready;
  ready = 0;
  g_pace_api.post = dlsym(RTLD_DEFAULT, "AChoreographer_postVsyncCallback");
  g_pace_api.length = dlsym(RTLD_DEFAULT, "AChoreographerFrameCallbackData_getFrameTimelinesLength");
  g_pace_api.vsync_id = dlsym(RTLD_DEFAULT, "AChoreographerFrameCallbackData_getFrameTimelineVsyncId");
  g_pace_api.present = (FrameNanos)dlsym(RTLD_DEFAULT, "AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos");
  g_pace_api.deadline = (FrameNanos)dlsym(RTLD_DEFAULT, "AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos");
  g_pace_api.set_timeline = dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setFrameTimeline");
  g_pace_api.set_desired = dlsym(RTLD_DEFAULT, "ASurfaceTransaction_setDesiredPresentTime");
  if (!g_pace_api.post || !g_pace_api.length || !g_pace_api.vsync_id || !g_pace_api.present ||
      !g_pace_api.deadline || !g_pace_api.set_timeline || !g_pace_api.set_desired)
    return 0;
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  ready = pthread_create(&t, &attr, pace_main, NULL) == 0;
  pthread_attr_destroy(&attr);
  LOGI("display link: pacing to the screen's vsync %s", ready ? "on" : "not possible");
  return ready;
}

// A frame's transaction: on a vsync of its own where the timelines say one is free in time
// (g_lock held).
static void pace(ASurfaceTransaction* t) {
  const int64_t now = now_ns();
  const int wake = now - g_last_frame_at >= 250000000;  // the vsync callbacks have stopped
  g_last_frame_at = now;
  if (!g_pace || !pace_ready()) return;
  if (wake && g_pace_looper) ALooper_wake(g_pace_looper);
  if (g_tl_count < 2 || now - g_tl_at > 2 * (g_tl_present[1] - g_tl_present[0])) return;  // stale
  const int64_t period = g_tl_present[1] - g_tl_present[0];
  if (period <= 0) return;
  for (int i = 0; i < g_tl_count; ++i) {
    if (g_tl_deadline[i] < now + 500000) continue;  // too late for this one (half a ms to spare)
    if (g_tl_present[i] <= g_last_present + period / 2) continue;  // the frame before has it
    // The earliest it can make is free: as it would go anyway, unless it is past the next
    // after that, which only a backlog makes (frames faster than the screen): those go as
    // they come, newer ones replacing older.
    int first = 0;
    while (first < g_tl_count && g_tl_deadline[first] < now + 500000) ++first;
    if (i > first + 1) return;
    if (i > first) ++g_stats_paced;
    g_pace_api.set_timeline(t, g_tl_id[i]);
    g_pace_api.set_desired(t, g_tl_present[i] - period / 2);
    g_last_present = g_tl_present[i];
    return;
  }
}

// Shows or hides the layer, and how much (g_lock held, g_layer there).
static void set_shown(ASurfaceTransaction* t) {
  int visible = g_shown && g_on_screen && g_alpha > 0;
  ASurfaceTransaction_setVisibility(t, g_layer->control,
                                    visible ? ASURFACE_TRANSACTION_VISIBILITY_SHOW : ASURFACE_TRANSACTION_VISIBILITY_HIDE);
  if (visible) ASurfaceTransaction_setBufferAlpha(t, g_layer->control, g_alpha);
}

// Places the layer and shows or hides it (g_lock held). With a buffer, a frame of it.
static void apply(AHardwareBuffer* buffer, uint32_t width, uint32_t height, int fence, uint32_t seq) {
  if (!g_layer) {
    if (fence >= 0) close(fence);
    if (buffer && g_client >= 0) send_released(g_client, seq);
    return;
  }
  ASurfaceTransaction* t = ASurfaceTransaction_create();
  if (buffer) {
    ASurfaceTransaction_setBuffer(t, g_layer->control, buffer, fence);
    ASurfaceTransaction_setBufferTransparency(t, g_layer->control, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    ARect source = {0, 0, (int32_t)width, (int32_t)height};
    ARect dest = {g_left, g_top, g_left + g_width, g_top + g_height};
    if (g_width > 0 && g_height > 0)
      ASurfaceTransaction_setGeometry(t, g_layer->control, &source, &dest, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    struct Shown* shown = calloc(1, sizeof *shown);
    shown->generation = g_generation;
    shown->replaced = g_on_screen;
    shown->replaced_seq = g_on_screen_seq;
    shown->layer = g_layer;
    ++g_layer->holds;
    ASurfaceTransaction_setOnComplete(t, shown, on_complete);
    pace(t);
    g_on_screen = 1;
    g_on_screen_seq = seq;
    if (width != g_frame_width || height != g_frame_height) g_size_changed = 1;
    g_frame_width = width, g_frame_height = height;
  }
  set_shown(t);
  ASurfaceTransaction_setZOrder(t, g_layer->control, 1);
  set_rate(t);
  ASurfaceTransaction_apply(t);
  ASurfaceTransaction_delete(t);
}

static void forget_buffers(void) {
  for (int i = 0; i < kBuffers; ++i) {
    if (g_buffers[i].buffer) AHardwareBuffer_release(g_buffers[i].buffer);
    g_buffers[i].buffer = NULL;
  }
}

// The app's end of a size change: DisplayLink.onFrameSize, on a thread of its own (this one
// may not be the main one, and the panel's layout is the main one's business).
static void tell_frame_size(void) {
  JNIEnv* env = NULL;
  if (!g_vm || !g_display_link || !g_on_frame_size) return;
  if ((*g_vm)->GetEnv(g_vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) {
    if ((*g_vm)->AttachCurrentThread(g_vm, (void**)&env, NULL) != JNI_OK) return;
    (*env)->CallStaticVoidMethod(env, g_display_link, g_on_frame_size);
    (*g_vm)->DetachCurrentThread(g_vm);
    return;
  }
  (*env)->CallStaticVoidMethod(env, g_display_link, g_on_frame_size);
}

static void serve(int fd) {
  pthread_mutex_lock(&g_lock);
  g_client = fd;
  ++g_generation;
  g_on_screen = 0;
  send_showing();
  pthread_mutex_unlock(&g_lock);
  LOGI("display link: the host is here");
  for (;;) {
    struct DisplayPacket p;
    char control[CMSG_SPACE(sizeof(int) * 4)];
    struct iovec iov = {&p, sizeof p};
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    ssize_t n = recvmsg(fd, &msg, MSG_CMSG_CLOEXEC);
    if (n < 0 && errno == EINTR) continue;
    if (n != (ssize_t)sizeof p) break;
    int fence = -1;
    for (struct cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
      if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
      int count = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
      for (int i = 0; i < count; ++i) {
        int got;
        memcpy(&got, CMSG_DATA(c) + i * sizeof(int), sizeof got);
        if (fence < 0) fence = got; else close(got);
      }
    }
    uint64_t id = (uint64_t)p.b << 32 | p.a;
    if (p.magic == kDisplayBuffer) {
      if (fence >= 0) close(fence);
      AHardwareBuffer* buffer = NULL;
      if (AHardwareBuffer_recvHandleFromUnixSocket(fd, &buffer) != 0 || !buffer) break;
      pthread_mutex_lock(&g_lock);
      int slot = -1;
      for (int i = 0; i < kBuffers; ++i)
        if (g_buffers[i].buffer && g_buffers[i].id == id) slot = i;
      for (int i = 0; slot < 0 && i < kBuffers; ++i)
        if (!g_buffers[i].buffer) slot = i;
      if (slot < 0) slot = (int)(id % kBuffers);
      if (g_buffers[slot].buffer && g_buffers[slot].id == id) {
        // The same buffer again (the host forgets what this end knows while the panel has no
        // surface): the handle held stays. Both carry the buffer's id, which SurfaceFlinger
        // caches the layer's buffers by; releasing the held one would uncache the id while the
        // new handle is sent as cached, and each frame in it would be lost ("invalid buffer id").
        AHardwareBuffer_release(buffer);
        g_buffers[slot].width = p.c, g_buffers[slot].height = p.d;
      } else {
        if (g_buffers[slot].buffer) AHardwareBuffer_release(g_buffers[slot].buffer);
        g_buffers[slot] = (struct Buffer){id, buffer, p.c, p.d};
      }
      pthread_mutex_unlock(&g_lock);
    } else if (p.magic == kDisplayFrame) {
      pthread_mutex_lock(&g_lock);
      struct Buffer* b = NULL;
      for (int i = 0; i < kBuffers; ++i)
        if (g_buffers[i].buffer && g_buffers[i].id == id) b = &g_buffers[i];
      int resized = 0;
      if (b) {
        ++g_frames;
        apply(b->buffer, b->width, b->height, fence, p.c);
        resized = g_size_changed;
        g_size_changed = 0;
      } else {
        if (fence >= 0) close(fence);
        send_released(fd, p.c);
      }
      pthread_mutex_unlock(&g_lock);
      if (resized) tell_frame_size();
    } else {
      if (fence >= 0) close(fence);
      break;
    }
  }
  pthread_mutex_lock(&g_lock);
  g_client = -1;
  ++g_generation;
  g_on_screen = 0;
  // The size stays: it is the guest's panel, which a new host draws the same, and a panel laid
  // out while no frame is coming (the app coming back to the front) reads it. The next frame is
  // news either way.
  g_size_changed = 1;
  forget_buffers();
  apply(NULL, 0, 0, -1, 0);  // the layer hides: what is under it shows
  pthread_mutex_unlock(&g_lock);
  close(fd);
  LOGI("display link: the host is gone");
}

static void* listen_main(void* arg) {
  (void)arg;
  struct sockaddr_un sa = {0};
  sa.sun_family = AF_UNIX;
  const size_t n = strlen(IDROID_DISPLAY_LINK_NAME);
  memcpy(sa.sun_path + 1, IDROID_DISPLAY_LINK_NAME, n);
  int ls = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
  if (ls < 0 || bind(ls, (struct sockaddr*)&sa, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) != 0 ||
      listen(ls, 1) != 0) {
    LOGI("display link: cannot listen: %s", strerror(errno));
    if (ls >= 0) close(ls);
    return NULL;
  }
  for (;;) {
    int fd = accept4(ls, NULL, NULL, SOCK_CLOEXEC);
    if (fd < 0) {
      if (errno == EINTR) continue;
      break;
    }
    serve(fd);
  }
  close(ls);
  return NULL;
}

// The surface the layer lies on (null: none), from the panel's view.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setSurface(JNIEnv* env, jclass cls, jobject surface) {
  if (g_vm == NULL) (*env)->GetJavaVM(env, &g_vm);
  if (g_display_link == NULL) g_display_link = (jclass)(*env)->NewGlobalRef(env, cls);
  if (g_on_frame_size == NULL) {
    g_on_frame_size = (*env)->GetStaticMethodID(env, cls, "onFrameSize", "()V");
    if (g_on_frame_size == NULL) (*env)->ExceptionClear(env);  // no such method: the panel stays as it is
  }
  pthread_mutex_lock(&g_lock);
  if (g_layer) layer_drop(g_layer);
  if (g_window) ANativeWindow_release(g_window);
  g_layer = NULL;
  g_window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
  ASurfaceControl* control = g_window ? ASurfaceControl_createFromWindow(g_window, "iDroid panel") : NULL;
  if (control) {
    g_layer = calloc(1, sizeof *g_layer);
    g_layer->control = control;
    g_layer->holds = 1;
  }
  g_rate_set = 0;  // a new layer has no rate yet
  // The frame that was on the old layer went with it.
  if (g_on_screen && g_client >= 0) send_released(g_client, g_on_screen_seq);
  g_on_screen = 0;
  send_showing();
  if (!g_started) {
    g_started = 1;
    pthread_t t;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_create(&t, &attr, listen_main, NULL);
    pthread_attr_destroy(&attr);
  }
  pthread_mutex_unlock(&g_lock);
}

// How many pictures a second the host sends at most.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setFrameRate(JNIEnv* env, jclass cls, jfloat hz) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_rate = hz;
  if (g_layer && g_rate != g_rate_set) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    set_rate(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
  }
  pthread_mutex_unlock(&g_lock);
}

// The panel's rectangle on the surface, in its pixels, and whether the panel is on.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setPanel(JNIEnv* env, jclass cls, jint left, jint top,
                                                                   jint width, jint height, jboolean on) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_left = left, g_top = top, g_width = width, g_height = height;
  g_shown = on;
  if (g_layer) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    if (g_on_screen && g_width > 0 && g_height > 0) {
      ARect source = {0, 0, (int32_t)g_frame_width, (int32_t)g_frame_height};
      ARect dest = {g_left, g_top, g_left + g_width, g_top + g_height};
      ASurfaceTransaction_setGeometry(t, g_layer->control, &source, &dest, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    }
    set_shown(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
  }
  pthread_mutex_unlock(&g_lock);
}

// How much the layer shows, from 0 (hidden) to 1: the panel fades in over the boot animation.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setAlpha(JNIEnv* env, jclass cls, jfloat alpha) {
  (void)env;
  (void)cls;
  if (alpha < 0) alpha = 0;
  if (alpha > 1) alpha = 1;
  pthread_mutex_lock(&g_lock);
  if (alpha != g_alpha) {
    g_alpha = alpha;
    if (g_layer) {
      ASurfaceTransaction* t = ASurfaceTransaction_create();
      set_shown(t);
      ASurfaceTransaction_apply(t);
      ASurfaceTransaction_delete(t);
    }
  }
  pthread_mutex_unlock(&g_lock);
}

// How many frames the host has sent: the panel tells from them when iOS's screen moves.
JNIEXPORT jlong JNICALL Java_dev_idroid_panel_DisplayLink_frameCount(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  int64_t n = g_frames;
  pthread_mutex_unlock(&g_lock);
  return n;
}

// files/guest-off "display-fence": a frame's release fence is waited for here (as before
// 2026-12-10), not handed to the host with the release.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setWaitRelease(JNIEnv* env, jclass cls, jboolean wait) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_wait_release = wait;
  pthread_mutex_unlock(&g_lock);
}

// files/guest-off "display-pace": frames go to the layer as they come, as before 2026-12-10.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setPace(JNIEnv* env, jclass cls, jboolean on) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_pace = on;
  pthread_mutex_unlock(&g_lock);
}

// The size of the picture the host's frames carry, as the last one said it, in one read: width
// in the high half, height in the low, and 0 where none has come. Under hardware rendering no
// frame reaches PanelView's bitmap, so this is what its layout reads the panel's shape from.
JNIEXPORT jlong JNICALL Java_dev_idroid_panel_DisplayLink_frameSizeNative(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  jlong size = (jlong)g_frame_width << 32 | (jlong)g_frame_height;
  pthread_mutex_unlock(&g_lock);
  return size;
}
