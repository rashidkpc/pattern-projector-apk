// Tiny V4L2 still-frame capture for the Magcubic HY320 Pro "HD camera".
// Usage: vcapture <dev> <out-base> [auto|mjpeg|yuyv|uyvy|rgb|raw] [w] [h] [exposure]
//
// Prints capabilities, formats, frame sizes and controls, then grabs one frame.
// No Android camera API is used (config.disable_cameraservice=true); this talks
// to /dev/video* directly.

#define _GNU_SOURCE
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
#include <sys/stat.h>
#include <sys/time.h>
#include <linux/videodev2.h>

static int xioctl(int fd, unsigned long req, void *arg) {
    int r;
    do { r = ioctl(fd, req, arg); } while (r == -1 && errno == EINTR);
    return r;
}

static const char *fcc(uint32_t f) {
    static char s[8];
    s[0] = (char)(f & 0xff);
    s[1] = (char)((f >> 8) & 0xff);
    s[2] = (char)((f >> 16) & 0xff);
    s[3] = (char)((f >> 24) & 0xff);
    s[4] = 0;
    for (int i = 0; i < 4; i++) if (s[i] < 32 || s[i] > 126) s[i] = '?';
    return s;
}

static uint8_t clip(int v) { return (uint8_t)(v < 0 ? 0 : (v > 255 ? 255 : v)); }

static void write_bmp(const char *path, const uint8_t *rgb, int w, int h) {
    int row = (w * 3 + 3) & ~3;
    uint32_t data_size = (uint32_t)row * (uint32_t)h;
    uint32_t file_size = 54 + data_size;
    unsigned char hdr[54];
    memset(hdr, 0, 54);
    hdr[0] = 'B'; hdr[1] = 'M';
    memcpy(hdr + 2, &file_size, 4);
    uint32_t off = 54; memcpy(hdr + 10, &off, 4);
    uint32_t ih = 40; memcpy(hdr + 14, &ih, 4);
    int32_t ww = w, hh = h; memcpy(hdr + 18, &ww, 4); memcpy(hdr + 22, &hh, 4);
    uint16_t planes = 1; memcpy(hdr + 26, &planes, 2);
    uint16_t bpp = 24; memcpy(hdr + 28, &bpp, 2);
    memcpy(hdr + 34, &data_size, 4);
    FILE *f = fopen(path, "wb");
    if (!f) { perror("fopen bmp"); return; }
    fwrite(hdr, 1, 54, f);
    unsigned char *line = calloc(1, row);
    if (!line) { fclose(f); return; }
    for (int y = h - 1; y >= 0; y--) {
        const uint8_t *src = rgb + (size_t)y * w * 3;
        for (int x = 0; x < w; x++) {
            line[x * 3 + 0] = src[x * 3 + 2];
            line[x * 3 + 1] = src[x * 3 + 1];
            line[x * 3 + 2] = src[x * 3 + 0];
        }
        fwrite(line, 1, row, f);
    }
    free(line);
    fclose(f);
}

static void yuv422_to_rgb(const uint8_t *p, uint8_t *rgb, int w, int h, int uyvy) {
    int n = w * h / 2;
    for (int i = 0; i < n; i++) {
        int y0 = p[i * 4 + 0], a = p[i * 4 + 1], y1 = p[i * 4 + 2], b = p[i * 4 + 3];
        int u = uyvy ? a : b;
        int v = uyvy ? b : a;
        int d = u - 128, e = v - 128;
        int c0 = y0 - 16, c1 = y1 - 16;
        int r0 = (298*c0 + 409*e + 128) >> 8;
        int g0 = (298*c0 - 100*d - 208*e + 128) >> 8;
        int b0 = (298*c0 + 516*d + 128) >> 8;
        int r1 = (298*c1 + 409*e + 128) >> 8;
        int g1 = (298*c1 - 100*d - 208*e + 128) >> 8;
        int b1 = (298*c1 + 516*d + 128) >> 8;
        rgb[(i*2)*3+0] = clip(r0); rgb[(i*2)*3+1] = clip(g0); rgb[(i*2)*3+2] = clip(b0);
        rgb[(i*2+1)*3+0] = clip(r1); rgb[(i*2+1)*3+1] = clip(g1); rgb[(i*2+1)*3+2] = clip(b1);
    }
}

static void bayer_to_rgb(const uint8_t *p, uint8_t *rgb, int w, int h) {
    for (int i = 0; i < w * h; i++) {
        uint8_t g = p[i];
        rgb[i*3+0] = g; rgb[i*3+1] = g; rgb[i*3+2] = g;
    }
}

static void print_controls(int fd) {
    struct v4l2_queryctrl q;
    memset(&q, 0, sizeof(q));
    q.id = V4L2_CTRL_FLAG_NEXT_CTRL;
    while (xioctl(fd, VIDIOC_QUERYCTRL, &q) == 0) {
        if (!(q.flags & V4L2_CTRL_FLAG_DISABLED)) {
            fprintf(stderr, "  ctrl 0x%08x %-26s min=%d max=%d step=%d def=%d\n",
                    q.id, (char *)q.name, q.minimum, q.maximum, q.step, q.default_value);
        }
        q.id |= V4L2_CTRL_FLAG_NEXT_CTRL;
    }
}

static void set_ctrl(int fd, uint32_t id, int32_t val) {
    struct v4l2_control c; c.id = id; c.value = val;
    if (xioctl(fd, VIDIOC_S_CTRL, &c) < 0)
        fprintf(stderr, "  SETCTRL 0x%x=%d FAILED: %s\n", id, val, strerror(errno));
    else
        fprintf(stderr, "  SETCTRL 0x%x=%d ok\n", id, val);
}

int main(int argc, char **argv) {
    const char *dev = argc > 1 ? argv[1] : "/dev/video0";
    const char *outbase = argc > 2 ? argv[2] : "/data/local/tmp/frame";
    const char *want = argc > 3 ? argv[3] : "auto";
    int reqw = argc > 4 ? atoi(argv[4]) : 1280;
    int reqh = argc > 5 ? atoi(argv[5]) : 720;
    int exposure = argc > 6 ? atoi(argv[6]) : -1;
    int wb_auto = argc > 7 ? atoi(argv[7]) : -1;
    int wb_temp = argc > 8 ? atoi(argv[8]) : -1;
    int brightness = argc > 9 ? atoi(argv[9]) : -1;
    int contrast = argc > 10 ? atoi(argv[10]) : -1;
    int saturation = argc > 11 ? atoi(argv[11]) : -1;

    int fd = open(dev, O_RDWR);
    if (fd < 0) { fprintf(stderr, "open %s: %s\n", dev, strerror(errno)); return 2; }

    struct v4l2_capability cap;
    memset(&cap, 0, sizeof(cap));
    if (xioctl(fd, VIDIOC_QUERYCAP, &cap) < 0) {
        fprintf(stderr, "QUERYCAP failed: %s\n", strerror(errno));
        close(fd); return 3;
    }
    fprintf(stderr, "driver=%s card=%s bus=%s caps=0x%08x\n",
            cap.driver, cap.card, cap.bus_info, cap.capabilities);

    int mplane = 0;
    if (cap.capabilities & V4L2_CAP_VIDEO_CAPTURE_MPLANE) mplane = 1;
    else if (!(cap.capabilities & V4L2_CAP_VIDEO_CAPTURE)) {
        fprintf(stderr, "no capture capability\n");
        close(fd); return 4;
    }
    fprintf(stderr, "capture type: %s\n", mplane ? "MPLANE" : "SINGLE-PLANE");

    // Enumerate formats + sizes
    uint32_t formats[64]; int nformats = 0;
    struct v4l2_fmtdesc d;
    memset(&d, 0, sizeof(d));
    d.type = mplane ? V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE : V4L2_BUF_TYPE_VIDEO_CAPTURE;
    while (d.index < 64 && xioctl(fd, VIDIOC_ENUM_FMT, &d) == 0) {
        fprintf(stderr, "format[%d] %s (%s) flags=0x%x\n", d.index, fcc(d.pixelformat), d.description, d.flags);
        if (nformats < 64) formats[nformats++] = d.pixelformat;
        struct v4l2_frmsizeenum fs;
        memset(&fs, 0, sizeof(fs));
        fs.pixel_format = d.pixelformat;
        fs.index = 0;
        while (xioctl(fd, VIDIOC_ENUM_FRAMESIZES, &fs) == 0) {
            if (fs.type == V4L2_FRMSIZE_TYPE_DISCRETE)
                fprintf(stderr, "    size %ux%u\n", fs.discrete.width, fs.discrete.height);
            else if (fs.type == V4L2_FRMSIZE_TYPE_STEPWISE)
                fprintf(stderr, "    size %ux%u..%ux%u step %ux%u\n",
                        fs.stepwise.min_width, fs.stepwise.min_height,
                        fs.stepwise.max_width, fs.stepwise.max_height,
                        fs.stepwise.step_width, fs.stepwise.step_height);
            fs.index++;
        }
        d.index++;
    }

    if (nformats == 0) { fprintf(stderr, "no formats\n"); close(fd); return 5; }

    uint32_t chosen = 0;
    for (int i = 0; i < nformats; i++) {
        uint32_t f = formats[i];
        if (!strcmp(want, "mjpeg") && f == V4L2_PIX_FMT_MJPEG) { chosen = f; break; }
        if (!strcmp(want, "yuyv") && f == V4L2_PIX_FMT_YUYV) { chosen = f; break; }
        if (!strcmp(want, "uyvy") && f == V4L2_PIX_FMT_UYVY) { chosen = f; break; }
        if (!strcmp(want, "rgb") && (f == V4L2_PIX_FMT_RGB24 || f == V4L2_PIX_FMT_BGR24)) { chosen = f; break; }
    }
    if (!chosen && strcmp(want, "raw")) {
        const uint32_t pref[] = { V4L2_PIX_FMT_MJPEG, V4L2_PIX_FMT_JPEG, V4L2_PIX_FMT_YUYV,
                                  V4L2_PIX_FMT_UYVY, V4L2_PIX_FMT_RGB24, V4L2_PIX_FMT_BGR24 };
        for (unsigned k = 0; k < sizeof(pref)/sizeof(pref[0]) && !chosen; k++)
            for (int i = 0; i < nformats; i++) if (formats[i] == pref[k]) { chosen = formats[i]; break; }
    }
    if (!chosen) chosen = formats[0];
    fprintf(stderr, "chosen format: %s\n", fcc(chosen));

    // Set format
    int w = reqw, h = reqh;
    struct v4l2_format fmt;
    memset(&fmt, 0, sizeof(fmt));
    if (mplane) {
        fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE;
        fmt.fmt.pix_mp.width = reqw;
        fmt.fmt.pix_mp.height = reqh;
        fmt.fmt.pix_mp.pixelformat = chosen;
        fmt.fmt.pix_mp.field = V4L2_FIELD_ANY;
    } else {
        fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        fmt.fmt.pix.width = reqw;
        fmt.fmt.pix.height = reqh;
        fmt.fmt.pix.pixelformat = chosen;
        fmt.fmt.pix.field = V4L2_FIELD_ANY;
    }
    if (xioctl(fd, VIDIOC_S_FMT, &fmt) < 0) {
        fprintf(stderr, "S_FMT failed: %s\n", strerror(errno));
        close(fd); return 6;
    }
    int num_planes = 1;
    if (mplane) {
        w = fmt.fmt.pix_mp.width; h = fmt.fmt.pix_mp.height;
        num_planes = fmt.fmt.pix_mp.num_planes > 0 ? fmt.fmt.pix_mp.num_planes : 1;
        fprintf(stderr, "S_FMT actual %ux%u %s planes=%d sizeimage=%u\n",
                w, h, fcc(fmt.fmt.pix_mp.pixelformat), num_planes,
                fmt.fmt.pix_mp.plane_fmt[0].sizeimage);
    } else {
        w = fmt.fmt.pix.width; h = fmt.fmt.pix.height;
        fprintf(stderr, "S_FMT actual %ux%u %s bpl=%u sizeimage=%u\n",
                w, h, fcc(fmt.fmt.pix.pixelformat),
                fmt.fmt.pix.bytesperline, fmt.fmt.pix.sizeimage);
    }

    print_controls(fd);
    if (exposure >= 0) {
        set_ctrl(fd, V4L2_CID_EXPOSURE_AUTO, V4L2_EXPOSURE_MANUAL);
        set_ctrl(fd, V4L2_CID_EXPOSURE_ABSOLUTE, exposure);
    }
    if (wb_auto >= 0) set_ctrl(fd, V4L2_CID_AUTO_WHITE_BALANCE, wb_auto);
    if (wb_temp >= 0) set_ctrl(fd, V4L2_CID_WHITE_BALANCE_TEMPERATURE, wb_temp);
    if (brightness >= 0) set_ctrl(fd, V4L2_CID_BRIGHTNESS, brightness);
    if (contrast >= 0) set_ctrl(fd, V4L2_CID_CONTRAST, contrast);
    if (saturation >= 0) set_ctrl(fd, V4L2_CID_SATURATION, saturation);

    // Request buffers
    struct v4l2_requestbuffers req;
    memset(&req, 0, sizeof(req));
    req.count = 4;
    req.type = mplane ? V4L2_BUF_TYPE_VIDEO_CAPTURE_MPLANE : V4L2_BUF_TYPE_VIDEO_CAPTURE;
    req.memory = V4L2_MEMORY_MMAP;
    if (xioctl(fd, VIDIOC_REQBUFS, &req) < 0) {
        fprintf(stderr, "REQBUFS failed: %s\n", strerror(errno));
        close(fd); return 7;
    }

    void *buffers[16]; size_t lengths[16];
    memset(buffers, 0, sizeof(buffers)); memset(lengths, 0, sizeof(lengths));
    for (unsigned i = 0; i < req.count && i < 16; i++) {
        struct v4l2_buffer b; struct v4l2_plane planes[VIDEO_MAX_PLANES];
        memset(&b, 0, sizeof(b)); memset(planes, 0, sizeof(planes));
        b.type = req.type; b.memory = V4L2_MEMORY_MMAP; b.index = i;
        if (mplane) { b.m.planes = planes; b.length = num_planes; }
        if (xioctl(fd, VIDIOC_QUERYBUF, &b) < 0) { fprintf(stderr, "QUERYBUF %u: %s\n", i, strerror(errno)); close(fd); return 8; }
        if (mplane) {
            size_t len = planes[0].length;
            void *p = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, planes[0].m.mem_offset);
            if (p == MAP_FAILED) { fprintf(stderr, "mmap %u: %s\n", i, strerror(errno)); close(fd); return 9; }
            buffers[i] = p; lengths[i] = len;
        } else {
            size_t len = b.length;
            void *p = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_SHARED, fd, b.m.offset);
            if (p == MAP_FAILED) { fprintf(stderr, "mmap %u: %s\n", i, strerror(errno)); close(fd); return 9; }
            buffers[i] = p; lengths[i] = len;
        }
        // queue
        memset(&b, 0, sizeof(b)); memset(planes, 0, sizeof(planes));
        b.type = req.type; b.memory = V4L2_MEMORY_MMAP; b.index = i;
        if (mplane) { b.m.planes = planes; b.length = num_planes; }
        if (xioctl(fd, VIDIOC_QBUF, &b) < 0) { fprintf(stderr, "QBUF %u: %s\n", i, strerror(errno)); close(fd); return 10; }
    }

    enum v4l2_buf_type bt = req.type;
    if (xioctl(fd, VIDIOC_STREAMON, &bt) < 0) {
        fprintf(stderr, "STREAMON failed: %s\n", strerror(errno));
        close(fd); return 11;
    }

    fd_set fds; FD_ZERO(&fds); FD_SET(fd, &fds);
    struct timeval tv; tv.tv_sec = 6; tv.tv_usec = 0;
    int sel = select(fd + 1, &fds, NULL, NULL, &tv);
    if (sel <= 0) { fprintf(stderr, "select timeout/err: %d %s\n", sel, strerror(errno)); xioctl(fd, VIDIOC_STREAMOFF, &bt); close(fd); return 12; }

    struct v4l2_buffer b; struct v4l2_plane planes[VIDEO_MAX_PLANES];
    memset(&b, 0, sizeof(b)); memset(planes, 0, sizeof(planes));
    b.type = req.type; b.memory = V4L2_MEMORY_MMAP;
    if (mplane) { b.m.planes = planes; b.length = num_planes; }
    if (xioctl(fd, VIDIOC_DQBUF, &b) < 0) { fprintf(stderr, "DQBUF failed: %s\n", strerror(errno)); close(fd); return 13; }

    size_t used = mplane ? planes[0].bytesused : b.bytesused;
    const uint8_t *data = (const uint8_t *)buffers[b.index];
    fprintf(stderr, "got frame index=%u bytesused=%zu\n", b.index, used);

    char outp[600];
    uint32_t pf = mplane ? fmt.fmt.pix_mp.pixelformat : fmt.fmt.pix.pixelformat;
    int wrote = 0;
    if (pf == V4L2_PIX_FMT_MJPEG || pf == V4L2_PIX_FMT_JPEG) {
        snprintf(outp, sizeof(outp), "%s.jpg", outbase);
        FILE *f = fopen(outp, "wb");
        if (f) { fwrite(data, 1, used, f); fclose(f); wrote = 1; }
    } else if (pf == V4L2_PIX_FMT_YUYV || pf == V4L2_PIX_FMT_UYVY) {
        uint8_t *rgb = malloc((size_t)w * h * 3);
        if (rgb) {
            yuv422_to_rgb(data, rgb, w, h, pf == V4L2_PIX_FMT_UYVY);
            snprintf(outp, sizeof(outp), "%s.bmp", outbase);
            write_bmp(outp, rgb, w, h); wrote = 1; free(rgb);
        }
    } else if (pf == V4L2_PIX_FMT_RGB24 || pf == V4L2_PIX_FMT_BGR24) {
        uint8_t *rgb = malloc((size_t)w * h * 3);
        if (rgb) {
            memcpy(rgb, data, (size_t)w * h * 3);
            if (pf == V4L2_PIX_FMT_BGR24) {
                for (size_t i = 0; i < (size_t)w * h; i++) {
                    uint8_t t = rgb[i*3]; rgb[i*3] = rgb[i*3+2]; rgb[i*3+2] = t;
                }
            }
            snprintf(outp, sizeof(outp), "%s.bmp", outbase);
            write_bmp(outp, rgb, w, h); wrote = 1; free(rgb);
        }
    } else if (pf == V4L2_PIX_FMT_SBGGR8 || pf == V4L2_PIX_FMT_SGBRG8 ||
               pf == V4L2_PIX_FMT_SGRBG8 || pf == V4L2_PIX_FMT_SRGGB8) {
        uint8_t *rgb = malloc((size_t)w * h * 3);
        if (rgb) {
            bayer_to_rgb(data, rgb, w, h);
            snprintf(outp, sizeof(outp), "%s.bmp", outbase);
            write_bmp(outp, rgb, w, h); wrote = 1; free(rgb);
        }
    } else {
        snprintf(outp, sizeof(outp), "%s.raw", outbase);
        FILE *f = fopen(outp, "wb");
        if (f) { fwrite(data, 1, used, f); fclose(f); wrote = 1; }
    }

    xioctl(fd, VIDIOC_STREAMOFF, &bt);
    if (wrote) fprintf(stderr, "SAVED %s (%dx%d, fmt=%s, bytes=%zu)\n", outp, w, h, fcc(pf), used);
    else fprintf(stderr, "SAVE FAILED\n");
    close(fd);
    return wrote ? 0 : 14;
}
