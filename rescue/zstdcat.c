/* Minimal streaming Zstandard decompressor (zstdcat) for vroot rescue/import rootfs.
 * Reads one or more concatenated zstd frames from file or stdin and writes raw
 * decompressed stream to stdout.
 */
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <zstd.h>

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t done = 0;
    while (done < len) {
        ssize_t w = write(fd, p + done, len - done);
        if (w < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        done += (size_t)w;
    }
    return 0;
}

static int decompress_fd(int in_fd, const char *label) {
    ZSTD_DStream *dstream = ZSTD_createDStream();
    if (!dstream) {
        fprintf(stderr, "zstdcat: failed to allocate ZSTD_DStream\n");
        return 1;
    }
    size_t init_rc = ZSTD_initDStream(dstream);
    if (ZSTD_isError(init_rc)) {
        fprintf(stderr, "zstdcat: init error: %s\n", ZSTD_getErrorName(init_rc));
        ZSTD_freeDStream(dstream);
        return 1;
    }

    size_t in_cap = ZSTD_DStreamInSize();
    size_t out_cap = ZSTD_DStreamOutSize();
    void *in_buf = malloc(in_cap);
    void *out_buf = malloc(out_cap);
    if (!in_buf || !out_buf) {
        fprintf(stderr, "zstdcat: out of memory\n");
        free(in_buf);
        free(out_buf);
        ZSTD_freeDStream(dstream);
        return 1;
    }

    size_t last_ret = 0;
    int saw_any = 0;
    for (;;) {
        ssize_t nread = read(in_fd, in_buf, in_cap);
        if (nread < 0) {
            if (errno == EINTR) continue;
            fprintf(stderr, "zstdcat: %s: %s\n", label, strerror(errno));
            free(in_buf);
            free(out_buf);
            ZSTD_freeDStream(dstream);
            return 1;
        }
        if (nread == 0) break;
        saw_any = 1;

        ZSTD_inBuffer input = { in_buf, (size_t)nread, 0 };
        while (input.pos < input.size) {
            ZSTD_outBuffer output = { out_buf, out_cap, 0 };
            size_t ret = ZSTD_decompressStream(dstream, &output, &input);
            if (ZSTD_isError(ret)) {
                fprintf(stderr, "zstdcat: %s: %s\n", label, ZSTD_getErrorName(ret));
                free(in_buf);
                free(out_buf);
                ZSTD_freeDStream(dstream);
                return 1;
            }
            if (output.pos > 0 && write_all(STDOUT_FILENO, out_buf, output.pos) < 0) {
                fprintf(stderr, "zstdcat: write stdout: %s\n", strerror(errno));
                free(in_buf);
                free(out_buf);
                ZSTD_freeDStream(dstream);
                return 1;
            }
            last_ret = ret;
        }
    }

    free(in_buf);
    free(out_buf);
    ZSTD_freeDStream(dstream);

    if (saw_any && last_ret != 0) {
        fprintf(stderr, "zstdcat: %s: truncated zstd frame\n", label);
        return 1;
    }
    return 0;
}

int main(int argc, char **argv) {
    int argi = 1;
    while (argi < argc && argv[argi][0] == '-' && argv[argi][1] != '\0') {
        if (strcmp(argv[argi], "--") == 0) {
            argi++;
            break;
        }
        /* Accept -d, -c, -dc, -f for compatibility with zstd -dc */
        const char *p = argv[argi] + 1;
        while (*p == 'd' || *p == 'c' || *p == 'f' || *p == 'q') p++;
        if (*p != '\0') {
            fprintf(stderr, "Usage: zstdcat [-dcf] [file...]\n");
            return 1;
        }
        argi++;
    }

    if (argi >= argc) {
        return decompress_fd(STDIN_FILENO, "<stdin>");
    }

    for (int i = argi; i < argc; i++) {
        if (strcmp(argv[i], "-") == 0) {
            if (decompress_fd(STDIN_FILENO, "<stdin>") != 0) return 1;
            continue;
        }
        int fd = open(argv[i], O_RDONLY);
        if (fd < 0) {
            fprintf(stderr, "zstdcat: %s: %s\n", argv[i], strerror(errno));
            return 1;
        }
        int rc = decompress_fd(fd, argv[i]);
        close(fd);
        if (rc != 0) return rc;
    }
    return 0;
}
