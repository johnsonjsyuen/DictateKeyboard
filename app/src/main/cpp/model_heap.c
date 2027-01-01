#include <jni.h>
#include <malloc.h>

// Android allocators can retain over a GiB of freed model pages for seconds or longer.
// Return unused pages once per unload, without changing the process allocation policy.
JNIEXPORT void JNICALL
Java_dev_patrickgold_florisboard_dictate_provider_ModelHeap_purge(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    mallopt(M_PURGE, 0);
}
