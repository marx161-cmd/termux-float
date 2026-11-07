/* THROWAWAY probe (plan 1, Task 1 Step 5): eagerly start a binder thread pool
 * in any process it is preloaded into. Proves/disproves the MediaCodec hang
 * hypothesis. The real fix is the lazy termux-binder-pool package. */
#include <dlfcn.h>
#include <stdio.h>
__attribute__((constructor)) static void start_pool(void) {
    void *h = dlopen("libbinder_ndk.so", RTLD_NOW);
    void (*start)(void) = h ? (void (*)(void))dlsym(h, "ABinderProcess_startThreadPool") : NULL;
    int (*setmax)(unsigned) = h ? (int (*)(unsigned))dlsym(h, "ABinderProcess_setThreadPoolMaxThreadCount") : NULL;
    if (setmax) setmax(4); /* must precede start: libbinder treats max 0 as "no pool" */
    if (start) start(); else fprintf(stderr, "binderpool-shim: no ABinderProcess_startThreadPool\n");
}
