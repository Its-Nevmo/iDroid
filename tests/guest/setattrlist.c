// SPDX-License-Identifier: GPL-3.0-or-later

// setattrlist, fsetattrlist, setattrlistat and utimensat: timestamps, mode, flags,
// symlink handling (FSOPT_NOFOLLOW / AT_SYMLINK_NOFOLLOW), and error checks.
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/attr.h>
#include <sys/stat.h>
#include <unistd.h>

static int fail(const char* what) {
  fprintf(stderr, "FAIL: %s (errno=%d)\n", what, errno);
  return 1;
}

int main(void) {
  char dir[] = "/tmp/setattrlist-XXXXXX";
  if (!mkdtemp(dir)) return fail("mkdtemp");

  int dfd = open(dir, O_RDONLY | O_DIRECTORY);
  if (dfd < 0) return fail("open dir");

  int fd = openat(dfd, "file", O_CREAT | O_RDWR | O_TRUNC, 0644);
  if (fd < 0) return fail("openat file");

  // 1. utimensat (calls setattrlistat in libsystem_kernel) sets atime and mtime.
  struct timespec ts[2] = {{1700000100, 123456000}, {1700000200, 654321000}};
  if (utimensat(dfd, "file", ts, 0) != 0) return fail("utimensat");
  struct stat st;
  if (fstat(fd, &st) != 0) return fail("fstat after utimensat");
  if (st.st_atimespec.tv_sec != 1700000100 || st.st_mtimespec.tv_sec != 1700000200)
    return fail("utimensat timestamps mismatch");

  // 2. setattrlistat with ATTR_CMN_MODTIME + ATTR_CMN_ACCESSMASK + ATTR_CMN_FLAGS.
  struct attrlist al = {0};
  al.bitmapcount = ATTR_BIT_MAP_COUNT;
  al.commonattr = ATTR_CMN_MODTIME | ATTR_CMN_ACCESSMASK | ATTR_CMN_FLAGS;
  struct {
    struct timespec mtime;
    uint32_t mode;
    uint32_t flags;
  } __attribute__((packed)) attrs = {{1700000300, 0}, 0640, UF_HIDDEN};
  if (setattrlistat(dfd, "file", &al, &attrs, sizeof attrs, 0) != 0)
    return fail("setattrlistat attrs");
  if (fstat(fd, &st) != 0) return fail("fstat after setattrlistat");
  if (st.st_mtimespec.tv_sec != 1700000300) return fail("setattrlistat mtime mismatch");
  if ((st.st_mode & 0777) != 0640) return fail("setattrlistat mode mismatch");
  if ((st.st_flags & UF_HIDDEN) == 0) return fail("setattrlistat flags mismatch");

  // 3. fsetattrlist updates mtime on an open fd.
  al.commonattr = ATTR_CMN_MODTIME;
  struct timespec m2 = {1700000400, 0};
  if (fsetattrlist(fd, &al, &m2, sizeof m2, 0) != 0) return fail("fsetattrlist");
  if (fstat(fd, &st) != 0) return fail("fstat after fsetattrlist");
  if (st.st_mtimespec.tv_sec != 1700000400) return fail("fsetattrlist mtime mismatch");

  // 4. utimensat with AT_SYMLINK_NOFOLLOW does not change the symlink target's mtime.
  if (symlinkat("file", dfd, "link") != 0) return fail("symlinkat");
  struct timespec lts[2] = {{1700000500, 0}, {1700000600, 0}};
  if (utimensat(dfd, "link", lts, AT_SYMLINK_NOFOLLOW) != 0) return fail("utimensat symlink");
  if (fstat(fd, &st) != 0) return fail("fstat target after symlink utimensat");
  if (st.st_mtimespec.tv_sec != 1700000400) return fail("symlink utimensat modified target");

  // 5. Error checks: ENOENT on missing file, EINVAL on truncated buffer or bad tv_nsec.
  errno = 0;
  if (setattrlistat(dfd, "missing", &al, &m2, sizeof m2, 0) == 0 || errno != ENOENT)
    return fail("expected ENOENT for missing file");
  errno = 0;
  if (setattrlistat(dfd, "file", &al, &m2, 4, 0) == 0 || errno != EINVAL)
    return fail("expected EINVAL for short buffer");
  struct timespec bad_ts = {1700000400, 1073741823 /*Linux UTIME_NOW*/};
  errno = 0;
  if (setattrlistat(dfd, "file", &al, &bad_ts, sizeof bad_ts, 0) == 0 || errno != EINVAL)
    return fail("expected EINVAL for out-of-range tv_nsec");

  close(fd);
  unlinkat(dfd, "link", 0);
  unlinkat(dfd, "file", 0);
  close(dfd);
  rmdir(dir);
  printf("done\n");
  return 0;
}
