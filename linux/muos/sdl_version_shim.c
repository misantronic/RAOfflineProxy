/* pygame-ce refuses to import when the loaded SDL2 is older than the one it was built
 * with. The H700 devices only draw through muOS's own SDL2, a 2.28 fork with a driver for
 * their screen, which has every function pygame-ce calls. This library is preloaded ahead
 * of it and reports at least the version pygame-ce expects.
 *
 * Raising PYGAME_CE_VERSION in fetch_vendor.sh means checking both again: this version and
 * that muOS's SDL2 still exports everything pygame-ce imports. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stddef.h>

#define BUILT_MAJOR 2
#define BUILT_MINOR 32
#define BUILT_PATCH 10

typedef struct {
    unsigned char major;
    unsigned char minor;
    unsigned char patch;
} SdlVersion;

static int packed(int major, int minor, int patch) {
    return (major << 16) | (minor << 8) | patch;
}

void SDL_GetVersion(SdlVersion *version) {
    void (*real)(SdlVersion *) = (void (*)(SdlVersion *))dlsym(RTLD_NEXT, "SDL_GetVersion");

    if (version == NULL) {
        return;
    }
    if (real != NULL) {
        real(version);
        if (version->major != BUILT_MAJOR ||
            packed(version->major, version->minor, version->patch) >=
                packed(BUILT_MAJOR, BUILT_MINOR, BUILT_PATCH)) {
            return;
        }
    }
    version->major = BUILT_MAJOR;
    version->minor = BUILT_MINOR;
    version->patch = BUILT_PATCH;
}
