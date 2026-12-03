// JNI wrapper: capture one YUYV frame from /dev/video0 and return NV21.
// Used by com.magcubic.patternprojector.CameraBridge.

#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#include <stdint.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/select.h>
#include <linux/videodev2.h>

static int last_w = 0;
static int last_h = 0;

static int xioctl(int fd, unsigned long req, void *arg) {
    int r;
    do { r = ioctl(fd, req, arg); } while (r == -1 && errno == EINTR);
    return r;
}

// Rotate an NV21 frame. rotate is degrees counter-clockwise (0/90/180/270).
static uint8_t *rotate_nv21(const uint8_t *src, int w, int h, int rotate, int *ow, int *oh) {
    if ((w & 1) || (h & 1)) return NULL;
    int rot = ((rotate % 360) + 360) % 360;
    int nw = h, nh = w;
    uint8_t *dst = (uint8_t *)malloc((size_t)nw * nh * 3 / 2);
    if (!dst) return NULL;
    const uint8_t *sy = src;
    uint8_t *dy = dst;
    for (int y = 0; y < nh; y++) {
        for (int x = 0; x < nw; x++) {
            int sx, syy;
            if (rot == 90) { sx = h - 1 - y; syy = x; }
            else if (rot == 180) { sx = w - 1 - x; syy = h - 1 - y; }
            else { sx = y; syy = w - 1 - x; }
            dy[(size_t)y * nw + x] = sy[(size_t)syy * w + sx];
        }
    }
    int uw = w / 2, uh = h / 2;
    int nuw = uh, nuh = uw;
    const uint8_t *suv = src + (size_t)w * h;
    uint8_t *duv = dst + (size_t)nw * nh;
    for (int y = 0; y < nuh; y++) {
        for (int x = 0; x < nuw; x++) {
            int sx, syy;
            if (rot == 90) { sx = uh - 1 - y; syy = x; }
            else if (rot == 180) { sx = uw - 1 - x; syy = uh - 1 - y; }
            else { sx = y; syy = uw - 1 - x; }
            duv[((size_t)y * nuw + x) * 2 + 0] = suv[((size_t)syy * uw + sx) * 2 + 0];
            duv[((size_t)y * nuw + x) * 2 + 1] = suv[((size_t)syy * uw + sx) * 2 + 1];
        }
    }
    *ow = nw;
    *oh = nh;
    return dst;
}

static int capture_yuyv(uint8_t **out, int *ow, int *oh, int exposure, int rotate) {
    int fd = -1;
    struct v4l2_buffer buf;
    struct v4l2_requestbuffers req;
    void *maps[8];
    size_t maplen[8];
    unsigned nbuf = 0;
    int r = 1;

    *out = NULL;
    memset(maps, 0, sizeof(maps));
    memset(maplen, 0, sizeof(maplen));

    fd = open("/dev/video0", O_RDWR);
    if (fd < 0) return 1;

    struct v4l2_capability cap;
    memset(&cap, 0, sizeof(cap));
    if (xioctl(fd, VIDIOC_QUERYCAP, &cap) < 0) { r = 2; goto done; }
    if (!(cap.capabilities & V4L2_CAP_VIDEO_CAPTURE)) { r = 3; goto done; }

    struct v4l2_format fmt;
    memset(&fmt, 0, sizeof(fmt));
    fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    fmt.fmt.pix.width = 640;
    fmt.fmt.pix.height = 480;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_YUYV;
    fmt.fmt.pix.field = V4L2_FIELD_ANY;
    if (xioctl(fd, VIDIOC_S_FMT, &fmt) < 0) { r = 4; goto done; }

    int w = fmt.fmt.pix.width;
    int h = fmt.fmt.pix.height;
    int bpl = fmt.fmt.pix.bytesperline > 0 ? fmt.fmt.pix.bytesperline : w * 2;
    if (fmt.fmt.pix.pixelformat != V4L2_PIX_FMT_YUYV) { r = 5; goto done; }

    if (exposure >= 0) {
        struct v4l2_control c;
        c.id = V4L2_CID_EXPOSURE_AUTO;
        c.value = V4L2_EXPOSURE_MANUAL;
        xioctl(fd, VIDIOC_S_CTRL, &c);
        c.id = V4L2_CID_EXPOSURE_ABSOLUTE;
        c.value = exposure;
        xioctl(fd, VIDIOC_S_CTRL, &c);
    }

    memset(&req, 0, sizeof(req));
    req.count = 4;
    req.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    req.memory = V4L2_MEMORY_MMAP;
    if (xioctl(fd, VIDIOC_REQBUFS, &req) < 0) { r = 6; goto done; }
    if (req.count < 1) { r = 7; goto done; }
    nbuf = req.count > 8 ? 8 : req.count;

    for (unsigned i = 0; i < nbuf; i++) {
        struct v4l2_buffer q;
        memset(&q, 0, sizeof(q));
        q.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        q.memory = V4L2_MEMORY_MMAP;
        q.index = i;
        if (xioctl(fd, VIDIOC_QUERYBUF, &q) < 0) { r = 8; goto done; }
        maplen[i] = q.length;
        maps[i] = mmap(NULL, q.length, PROT_READ | PROT_WRITE, MAP_SHARED, fd, q.m.offset);
        if (maps[i] == MAP_FAILED) { maps[i] = NULL; r = 9; goto done; }
        if (xioctl(fd, VIDIOC_QBUF, &q) < 0) { r = 10; goto done; }
    }

    enum v4l2_buf_type bt = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (xioctl(fd, VIDIOC_STREAMON, &bt) < 0) { r = 11; goto done; }

    fd_set fds;
    FD_ZERO(&fds);
    FD_SET(fd, &fds);
    struct timeval tv;
    tv.tv_sec = 6;
    tv.tv_usec = 0;
    int sel = select(fd + 1, &fds, NULL, NULL, &tv);
    if (sel <= 0) { xioctl(fd, VIDIOC_STREAMOFF, &bt); r = 12; goto done; }

    memset(&buf, 0, sizeof(buf));
    buf.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    buf.memory = V4L2_MEMORY_MMAP;
    if (xioctl(fd, VIDIOC_DQBUF, &buf) < 0) { xioctl(fd, VIDIOC_STREAMOFF, &bt); r = 13; goto done; }

    xioctl(fd, VIDIOC_STREAMOFF, &bt);

    if (buf.index >= nbuf || maps[buf.index] == NULL) { r = 14; goto done; }

    const uint8_t *p = (const uint8_t *)maps[buf.index];
    size_t nvsize = (size_t)w * h * 3 / 2;
    uint8_t *nv = (uint8_t *)malloc(nvsize);
    if (!nv) { r = 15; goto done; }

    // Y plane
    for (int y = 0; y < h; y++) {
        const uint8_t *src = p + (size_t)y * bpl;
        uint8_t *dst = nv + (size_t)y * w;
        for (int x = 0; x < w; x += 2) {
            dst[x] = src[x * 2];
            if (x + 1 < w) dst[x + 1] = src[x * 2 + 2];
        }
    }
    // UV plane: NV21 = V,U interleaved, one pair per 2x2 block.
    uint8_t *uv = nv + (size_t)w * h;
    memset(uv, 128, (size_t)w * h / 2);
    for (int y = 0; y < h; y += 2) {
        const uint8_t *src = p + (size_t)y * bpl;
        for (int x = 0; x < w; x += 2) {
            uint8_t u = src[x * 2 + 1];
            uint8_t v = src[x * 2 + 3];
            size_t o = ((size_t)(y / 2) * (w / 2) + (size_t)(x / 2)) * 2;
            if (o + 1 < (size_t)w * h / 2) { uv[o] = v; uv[o + 1] = u; }
        }
    }

    {
        int rot = ((rotate % 360) + 360) % 360;
        if (rot != 0) {
            int rw = 0, rh = 0;
            uint8_t *rotated = rotate_nv21(nv, w, h, rot, &rw, &rh);
            if (rotated) {
                free(nv);
                nv = rotated;
                w = rw;
                h = rh;
            }
        }
    }

    *out = nv;
    *ow = w;
    *oh = h;
    r = 0;

done:
    if (nbuf) {
        for (unsigned i = 0; i < nbuf; i++) {
            if (maps[i]) munmap(maps[i], maplen[i]);
        }
    }
    if (fd >= 0) close(fd);
    return r;
}

JNIEXPORT jbyteArray JNICALL
Java_com_magcubic_patternprojector_CameraBridge_captureNv21(JNIEnv *env, jclass clazz, jint exposure, jint rotate) {
    (void)clazz;
    uint8_t *nv = NULL;
    int w = 0, h = 0;
    int rc = -1;
    // The UVC device occasionally needs a moment to be released between opens;
    // retry a few times before giving up.
    for (int attempt = 0; attempt < 4; attempt++) {
        rc = capture_yuyv(&nv, &w, &h, exposure, rotate);
        if (rc == 0 && nv != NULL) {
            break;
        }
        if (nv) { free(nv); nv = NULL; }
        usleep(300000);
    }
    if (rc != 0 || nv == NULL) {
        if (nv) free(nv);
        return NULL;
    }
    last_w = w;
    last_h = h;
    jsize len = (jsize)((size_t)w * h * 3 / 2);
    jbyteArray arr = (*env)->NewByteArray(env, len);
    if (arr != NULL) {
        (*env)->SetByteArrayRegion(env, arr, 0, len, (const jbyte *)nv);
    }
    free(nv);
    return arr;
}

JNIEXPORT jint JNICALL
Java_com_magcubic_patternprojector_CameraBridge_lastWidth(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return last_w;
}

JNIEXPORT jint JNICALL
Java_com_magcubic_patternprojector_CameraBridge_lastHeight(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return last_h;
}
