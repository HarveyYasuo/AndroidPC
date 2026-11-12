/* Device-only smoke test; packaged in androidTest, never in the production APK. */
#include <dlfcn.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <pulse/pulseaudio.h>

static int found_sink;
static void sink_info(pa_context *context, const pa_sink_info *info, int end, void *userdata) {
    (void)context;
    (void)userdata;
    if (!end && info && strcmp(info->name, "AAudioSink") == 0) {
        found_sink = 1;
        printf("sink=%s rate=%u channels=%u\n", info->name, info->sample_spec.rate, info->sample_spec.channels);
    }
}

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    alarm(15);
    void *common = dlopen("libpulsecommon-13.0.so", RTLD_NOW);
    size_t (*page_size)(void) = common ? (size_t (*)(void))dlsym(common, "pa_page_size") : NULL;
    if (!page_size || page_size() != (size_t)sysconf(_SC_PAGESIZE)) {
        fprintf(stderr, "PulseAudio page-size mismatch or missing symbol\n");
        return 3;
    }
    printf("page_size=%zu libpulse=%s\n", page_size(), pa_get_library_version());
    pa_mainloop *loop = pa_mainloop_new();
    pa_context *context = pa_context_new(pa_mainloop_get_api(loop), "AndroidPC compatibility probe");
    if (pa_context_connect(context, argv[1], PA_CONTEXT_NOAUTOSPAWN, NULL) < 0) return 4;
    while (pa_context_get_state(context) != PA_CONTEXT_READY) {
        if (!PA_CONTEXT_IS_GOOD(pa_context_get_state(context)) || pa_mainloop_iterate(loop, 1, NULL) < 0) return 5;
    }
    pa_operation *operation = pa_context_get_sink_info_list(context, sink_info, NULL);
    if (!operation) return 6;
    while (pa_operation_get_state(operation) == PA_OPERATION_RUNNING) {
        if (pa_mainloop_iterate(loop, 1, NULL) < 0) return 7;
    }
    pa_operation_unref(operation);
    pa_context_disconnect(context);
    pa_context_unref(context);
    pa_mainloop_free(loop);
    dlclose(common);
    return found_sink ? 0 : 8;
}
