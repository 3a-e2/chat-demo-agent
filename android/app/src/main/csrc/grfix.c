
/* guest 里查不到的 gid（Android 的 app gid、sdcard_rw gid 等）合成一个名字，
   让 groups / id / ls 不再刷 "cannot find name for group ID 20281"。
   用 -nostdlib 链接：只留 dlsym/snprintf/memcpy 这类未定义符号，运行时由宿主 glibc 解析。 */
#define _GNU_SOURCE
#include <grp.h>
#include <errno.h>
#include <string.h>
#include <stdio.h>
#include <stddef.h>
#include <dlfcn.h>

static struct group *(*real_ggid)(gid_t);
static int (*real_ggid_r)(gid_t, struct group *, char *, size_t, struct group **);

static void grfix_init(void) {
    if (!real_ggid) real_ggid = (struct group *(*)(gid_t)) dlsym(RTLD_NEXT, "getgrgid");
    if (!real_ggid_r) real_ggid_r = (int (*)(gid_t, struct group *, char *, size_t, struct group **))
            dlsym(RTLD_NEXT, "getgrgid_r");
}

static int synth(gid_t gid, struct group *grp, char *buf, size_t buflen, struct group **result) {
    char name[32];
    int n = snprintf(name, sizeof name, "android_g%u", (unsigned) gid);
    if (n < 0) n = 0;
    if ((size_t) n >= sizeof name) n = (int) sizeof name - 1;
    size_t off = (size_t) n + 1 + 2;
    off = (off + sizeof(char *) - 1) & ~(sizeof(char *) - 1);
    if (!buf || buflen < off + sizeof(char *)) {
        if (result) *result = NULL;
        return ERANGE;
    }
    char *p = buf;
    memcpy(p, name, (size_t) n + 1);
    grp->gr_name = p;
    p += n + 1;
    grp->gr_passwd = p;
    p[0] = 'x';
    p[1] = '\0';
    grp->gr_gid = gid;
    grp->gr_mem = (char **) (buf + off);
    grp->gr_mem[0] = NULL;
    if (result) *result = grp;
    return 0;
}

struct group *getgrgid(gid_t gid) {
    grfix_init();
    struct group *r = real_ggid ? real_ggid(gid) : NULL;
    if (r) return r;
    static struct group g;
    static char b[64];
    return synth(gid, &g, b, sizeof b, NULL) == 0 ? &g : NULL;
}

int getgrgid_r(gid_t gid, struct group *grp, char *buf, size_t buflen, struct group **result) {
    grfix_init();
    if (real_ggid_r) {
        int rc = real_ggid_r(gid, grp, buf, buflen, result);
        if (rc == 0 && result && *result) return 0;
        if (rc == ERANGE) return ERANGE;
        if (rc != 0 && rc != ENOENT) return rc;
    }
    return synth(gid, grp, buf, buflen, result);
}
