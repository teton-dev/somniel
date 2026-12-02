/* Atmosphere-style IPS code patches ("exefs patches"): a file named after a module's build id (hex, trailing zero bytes
 * may be left off) with the .ips extension is applied to that module right after it is loaded, before Somniel rewrites
 * svc/tpidr instructions and installs its hooks, so patched code gets the same treatment as the game's own.
 *
 * Searched, in name order (the folder is the patch's name; a folder that is moved away is a patch switched off):
 *   <data>/sd/atmosphere/exefs_patches/<name>/<build id>.ips   (the console layout)
 *   <data>/sd/engage/mods/<name>/<build id>.ips                 (where the sidebar's mod import puts them)
 *
 * Format: "PATCH" (24-bit offsets, ends with "EOF") or "IPS32" (32-bit offsets, ends with "EEOF"). Each record is a
 * big-endian offset, a 16-bit size and that many bytes; size 0 is a run: 16-bit count and one byte. Offsets count from
 * the start of the NSO file header, so the module offset is offset - 0x100 (Atmosphere's convention).
 *
 * The file is untrusted: every record is checked against the module's loaded segments before anything is written, and
 * a file with any bad record is skipped whole, never half-applied. */

#include <ctype.h>
#include <dirent.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

#include "debug_log.h"
#include "guest.h"

extern const char *som_data_dir(void);

#define NSO_HEADER_SIZE 0x100u
#define IPS_MAX_BYTES (16u << 20)

static uint32_t be(const uint8_t *p, int n) {
    uint32_t v = 0;
    for (int i = 0; i < n; i++) v = v << 8 | p[i];
    return v;
}

/* name is "<hex>.ips"; it matches when the hex digits equal the start of the build id and the rest of the id is zero */
static int name_matches(const char *name, const uint8_t id[32]) {
    size_t len = strlen(name);
    if (len < 6 || strcasecmp(name + len - 4, ".ips") != 0) return 0;
    size_t hex = len - 4;
    if (hex % 2 || hex > 64) return 0;
    uint8_t want[32] = {0};
    for (size_t i = 0; i < hex; i += 2) {
        if (!isxdigit((unsigned char)name[i]) || !isxdigit((unsigned char)name[i + 1])) return 0;
        char b[3] = {name[i], name[i + 1], 0};
        want[i / 2] = (uint8_t)strtoul(b, NULL, 16);
    }
    return memcmp(want, id, 32) == 0;
}

/* Walks the records. With apply == 0 it only validates; returns the record count, or -1 with *why set. */
static int ips_walk(const uint8_t *p, size_t n, const NsoModule *m, int apply, size_t *bytes, const char **why) {
    int is32 = n >= 5 && !memcmp(p, "IPS32", 5);
    if (!is32 && !(n >= 5 && !memcmp(p, "PATCH", 5))) return *why = "not an IPS file", -1;
    const int ow = is32 ? 4 : 3;
    const char *eof = is32 ? "EEOF" : "EOF";
    const uint64_t limit = (uint64_t)m->data_off + m->data_size; /* file-backed part of the image (bss excluded) */
    size_t pos = 5;
    int recs = 0;
    *bytes = 0;
    for (;;) {
        if (pos + (size_t)ow > n) return *why = "truncated (no end marker)", -1;
        if (!memcmp(p + pos, eof, (size_t)ow)) return recs; /* trailing data (IPS truncation extension) is ignored */
        uint32_t off = be(p + pos, ow);
        pos += (size_t)ow;
        if (pos + 2 > n) return *why = "truncated record", -1;
        uint32_t size = be(p + pos, 2);
        pos += 2;
        uint32_t count = size;
        const uint8_t *src = p + pos;
        int run = size == 0;
        if (run) {
            if (pos + 3 > n) return *why = "truncated run", -1;
            count = be(p + pos, 2);
            src = p + pos + 2;
            pos += 3;
        } else {
            if (pos + size > n) return *why = "truncated data", -1;
            pos += size;
        }
        if (off < NSO_HEADER_SIZE) return *why = "record inside the NSO header", -1;
        uint64_t rva = off - NSO_HEADER_SIZE;
        if (rva + count > limit) return *why = "record outside the module", -1;
        if (apply) {
            uint8_t *dst = (uint8_t *)(uintptr_t)(m->base + rva);
            if (run) memset(dst, *src, count);
            else memcpy(dst, src, count);
        }
        *bytes += count;
        recs++;
    }
}

static void apply_file(const char *path, const NsoModule *m) {
    FILE *f = fopen(path, "rb");
    if (!f) return;
    uint8_t *buf = NULL;
    long n = -1;
    if (fseek(f, 0, SEEK_END) == 0) n = ftell(f);
    if (n > 0 && (unsigned long)n <= IPS_MAX_BYTES && fseek(f, 0, SEEK_SET) == 0 && (buf = malloc((size_t)n)) &&
        fread(buf, 1, (size_t)n, f) != (size_t)n) {
        free(buf);
        buf = NULL;
    }
    fclose(f);
    if (!buf) {
        som_log("exefs patch: %s unreadable or too large; skipped", path);
        return;
    }
    const char *why = NULL;
    size_t bytes;
    int recs = ips_walk(buf, (size_t)n, m, 0, &bytes, &why);
    if (recs < 0) som_log("exefs patch: %s rejected (%s); nothing applied", path, why);
    else {
        ips_walk(buf, (size_t)n, m, 1, &bytes, &why);
        som_log("exefs patch: applied %s to %s (%d records, %zu bytes)", path, m->name, recs, bytes);
    }
    free(buf);
}

static void scan_root(const char *root, const NsoModule *m) {
    struct dirent **mods;
    int nmods = scandir(root, &mods, NULL, alphasort);
    if (nmods < 0) return;
    for (int i = 0; i < nmods; i++) {
        char dir[700];
        if (mods[i]->d_name[0] != '.' && snprintf(dir, sizeof dir, "%s/%s", root, mods[i]->d_name) < (int)sizeof dir) {
            DIR *d = opendir(dir);
            struct dirent *e;
            while (d && (e = readdir(d))) {
                char path[1000];
                if (name_matches(e->d_name, m->build_id) &&
                    snprintf(path, sizeof path, "%s/%s", dir, e->d_name) < (int)sizeof path)
                    apply_file(path, m);
            }
            if (d) closedir(d);
        }
        free(mods[i]);
    }
    free(mods);
}

void exefs_patches_apply(const NsoModule *m) {
    const char *data = som_data_dir();
    if (!data || !data[0]) return;
    static const char *const roots[] = {"sd/atmosphere/exefs_patches", "sd/engage/mods"};
    for (size_t i = 0; i < sizeof roots / sizeof roots[0]; i++) {
        char root[600];
        snprintf(root, sizeof root, "%s/%s", data, roots[i]);
        scan_root(root, m);
    }
}
