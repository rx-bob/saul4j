#include <jni.h>
#include <limits.h>
#include "libsaul.h"

#define JNI_METHOD(name) Java_dev_saul4j_internal_JniBackend_##name

typedef struct {
    jbyteArray array;
    SaulBytes bytes;
} Input;

static bool read_inputs(JNIEnv *env, Input *inputs, size_t count) {
    static const uint8_t empty = 0;
    for (size_t i = 0; i < count; i++) {
        if (inputs[i].array == NULL) continue;
        inputs[i].bytes.len = (size_t)(*env)->GetArrayLength(env, inputs[i].array);
        if (inputs[i].bytes.len == 0) {
            inputs[i].bytes.ptr = &empty;
            continue;
        }
        inputs[i].bytes.ptr = (const uint8_t *)(*env)->GetByteArrayElements(env, inputs[i].array, NULL);
        if (inputs[i].bytes.ptr == NULL) return false;
    }
    return true;
}

static void release_inputs(JNIEnv *env, Input *inputs, size_t count) {
    for (size_t i = 0; i < count; i++) {
        if (inputs[i].bytes.ptr != NULL && inputs[i].bytes.len != 0) {
            (*env)->ReleaseByteArrayElements(env, inputs[i].array, (jbyte *)inputs[i].bytes.ptr, JNI_ABORT);
        }
    }
}

static jbyteArray copy_output(JNIEnv *env, SaulBytes bytes) {
    jbyteArray output = NULL;
    if (bytes.len <= INT_MAX) {
        output = (*env)->NewByteArray(env, (jsize)bytes.len);
        if (output != NULL && bytes.len != 0) {
            (*env)->SetByteArrayRegion(env, output, 0, (jsize)bytes.len, (const jbyte *)bytes.ptr);
        }
    } else {
        jclass exception = (*env)->FindClass(env, "java/lang/OutOfMemoryError");
        if (exception != NULL) (*env)->ThrowNew(env, exception, "libsaul output exceeds Java array size");
    }
    saul_bytes_free(bytes);
    return output;
}

JNIEXPORT jlong JNICALL JNI_METHOD(bundleCompile)(JNIEnv *env, jobject self,
    jbyteArray laws_name, jbyteArray laws_source, jbyteArray proof_name, jbyteArray proof_source) {
    (void)self;
    Input inputs[] = { {.array = laws_name}, {.array = laws_source}, {.array = proof_name}, {.array = proof_source} };
    SaulBundle *bundle = NULL;
    if (read_inputs(env, inputs, 4)) {
        bundle = saul_bundle_compile(inputs[0].bytes, inputs[1].bytes, inputs[2].bytes, inputs[3].bytes);
    }
    release_inputs(env, inputs, 4);
    return (jlong)(intptr_t)bundle;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(bundleVerify)(JNIEnv *env, jobject self, jlong bundle) {
    (void)self;
    return copy_output(env, saul_bundle_verify((SaulBundle *)(intptr_t)bundle));
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(machineDescribe)(JNIEnv *env, jobject self,
    jlong bundle, jbyteArray machine) {
    (void)self;
    Input input = {.array = machine};
    bool read = read_inputs(env, &input, 1);
    SaulBytes output = {0};
    if (read) output = saul_machine_describe((SaulBundle *)(intptr_t)bundle, input.bytes);
    release_inputs(env, &input, 1);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(modelRender)(JNIEnv *env, jobject self, jbyteArray request) {
    (void)self;
    Input input = {.array = request};
    bool read = read_inputs(env, &input, 1);
    SaulBytes output = {0};
    if (read) output = saul_model_render(input.bytes);
    release_inputs(env, &input, 1);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(machineExportObligations)(JNIEnv *env, jobject self,
    jlong bundle, jbyteArray machine, jint version) {
    (void)self;
    Input input = {.array = machine};
    bool read = read_inputs(env, &input, 1);
    SaulBytes output = {0};
    if (read) output = saul_machine_export_obligations((SaulBundle *)(intptr_t)bundle, input.bytes, (uint32_t)version);
    release_inputs(env, &input, 1);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(machineInit)(JNIEnv *env, jobject self,
    jlong bundle, jbyteArray machine, jbyteArray args) {
    (void)self;
    Input inputs[] = { {.array = machine}, {.array = args} };
    bool read = read_inputs(env, inputs, 2);
    SaulBytes output = {0};
    if (read) output = saul_machine_init((SaulBundle *)(intptr_t)bundle, inputs[0].bytes, inputs[1].bytes);
    release_inputs(env, inputs, 2);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(machineValidateTrace)(JNIEnv *env, jobject self,
    jlong bundle, jbyteArray machine, jbyteArray trace) {
    (void)self;
    Input inputs[] = { {.array = machine}, {.array = trace} };
    bool read = read_inputs(env, inputs, 2);
    SaulBytes output = {0};
    if (read) output = saul_machine_validate_trace((SaulBundle *)(intptr_t)bundle, inputs[0].bytes, inputs[1].bytes);
    release_inputs(env, inputs, 2);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(machineStep)(JNIEnv *env, jobject self,
    jlong bundle, jbyteArray machine, jbyteArray state, jbyteArray action) {
    (void)self;
    Input inputs[] = { {.array = machine}, {.array = state}, {.array = action} };
    bool read = read_inputs(env, inputs, 3);
    SaulBytes output = {0};
    if (read) output = saul_machine_step((SaulBundle *)(intptr_t)bundle, inputs[0].bytes, inputs[1].bytes, inputs[2].bytes);
    release_inputs(env, inputs, 3);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(machineGenerateTraces)(JNIEnv *env, jobject self,
    jlong bundle, jbyteArray machine, jlong seed, jint count, jint max_steps) {
    (void)self;
    if (count < 0 || max_steps < 0) {
        jclass exception = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
        if (exception != NULL) (*env)->ThrowNew(env, exception, "negative trace count or length");
        return NULL;
    }
    Input input = {.array = machine};
    bool read = read_inputs(env, &input, 1);
    SaulBytes output = {0};
    if (read) output = saul_machine_generate_traces((SaulBundle *)(intptr_t)bundle, input.bytes,
        (uint64_t)seed, (uint32_t)count, (uint32_t)max_steps);
    release_inputs(env, &input, 1);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT jlong JNICALL JNI_METHOD(replayStart)(JNIEnv *env, jobject self,
    jlong bundle, jbyteArray machine) {
    (void)self;
    Input input = {.array = machine};
    SaulReplay *replay = NULL;
    if (read_inputs(env, &input, 1)) {
        replay = saul_replay_start((SaulBundle *)(intptr_t)bundle, input.bytes);
    }
    release_inputs(env, &input, 1);
    return (jlong)(intptr_t)replay;
}

JNIEXPORT jlong JNICALL JNI_METHOD(coverageStart)(JNIEnv *env, jobject self,
    jlong bundle, jbyteArray machine) {
    (void)self;
    Input input = {.array = machine};
    SaulCoverage *coverage = NULL;
    if (read_inputs(env, &input, 1)) {
        coverage = saul_coverage_start((SaulBundle *)(intptr_t)bundle, input.bytes);
    }
    release_inputs(env, &input, 1);
    return (jlong)(intptr_t)coverage;
}

JNIEXPORT jlong JNICALL JNI_METHOD(replayStartCovered)(JNIEnv *env, jobject self,
    jlong coverage, jint purpose) {
    (void)env;
    (void)self;
    return (jlong)(intptr_t)saul_replay_start_covered((SaulCoverage *)(intptr_t)coverage, (uint32_t)purpose);
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(coverageReportRequired)(JNIEnv *env, jobject self,
    jlong coverage, jbyteArray required) {
    (void)self;
    Input input = {.array = required};
    SaulBytes output = {0};
    bool read = read_inputs(env, &input, 1);
    if (read) output = saul_coverage_report_required((SaulCoverage *)(intptr_t)coverage, input.bytes);
    release_inputs(env, &input, 1);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(coverageSearch)(JNIEnv *env, jobject self,
    jlong coverage, jbyteArray request) {
    (void)self;
    Input input = {.array = request};
    SaulBytes output = {0};
    bool read = read_inputs(env, &input, 1);
    if (read) output = saul_coverage_search((SaulCoverage *)(intptr_t)coverage, input.bytes);
    release_inputs(env, &input, 1);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT void JNICALL JNI_METHOD(coverageFree)(JNIEnv *env, jobject self, jlong coverage) {
    (void)env;
    (void)self;
    saul_coverage_free((SaulCoverage *)(intptr_t)coverage);
}

static jbyteArray replay_call(JNIEnv *env, jlong replay, jbyteArray json,
    SaulBytes (*operation)(SaulReplay *, SaulBytes)) {
    Input input = {.array = json};
    bool read = read_inputs(env, &input, 1);
    SaulBytes output = {0};
    if (read) output = operation((SaulReplay *)(intptr_t)replay, input.bytes);
    release_inputs(env, &input, 1);
    return read ? copy_output(env, output) : NULL;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(replayBeginInit)(JNIEnv *env, jobject self,
    jlong replay, jbyteArray args) {
    (void)self;
    return replay_call(env, replay, args, saul_replay_begin_init);
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(replayFinishInit)(JNIEnv *env, jobject self,
    jlong replay, jbyteArray observation) {
    (void)self;
    return replay_call(env, replay, observation, saul_replay_finish_init);
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(replayBeginAction)(JNIEnv *env, jobject self,
    jlong replay, jbyteArray action) {
    (void)self;
    return replay_call(env, replay, action, saul_replay_begin_action);
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(replayFinishAction)(JNIEnv *env, jobject self,
    jlong replay, jbyteArray observation) {
    (void)self;
    return replay_call(env, replay, observation, saul_replay_finish_action);
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(replayWorldRead)(JNIEnv *env, jobject self,
    jlong replay, jbyteArray field) {
    (void)self;
    return replay_call(env, replay, field, saul_replay_world_read);
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(replayApplyEnvironment)(JNIEnv *env, jobject self,
    jlong replay, jbyteArray action) {
    (void)self;
    return replay_call(env, replay, action, saul_replay_apply_environment);
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(replayCallEffect)(JNIEnv *env, jobject self,
    jlong replay, jbyteArray effect) {
    (void)self;
    return replay_call(env, replay, effect, saul_replay_call_effect);
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(replayNextAction)(JNIEnv *env, jobject self,
    jlong replay, jlong seed) {
    (void)self;
    return copy_output(env, saul_replay_next_action((SaulReplay *)(intptr_t)replay, (uint64_t)seed));
}

JNIEXPORT void JNICALL JNI_METHOD(replayFree)(JNIEnv *env, jobject self, jlong replay) {
    (void)env;
    (void)self;
    saul_replay_free((SaulReplay *)(intptr_t)replay);
}

JNIEXPORT jlong JNICALL JNI_METHOD(shrinkerStart)(JNIEnv *env, jobject self,
    jlong bundle, jbyteArray machine, jbyteArray trace) {
    (void)self;
    Input inputs[] = { {.array = machine}, {.array = trace} };
    SaulShrinker *shrinker = NULL;
    if (read_inputs(env, inputs, 2)) {
        shrinker = saul_shrinker_start((SaulBundle *)(intptr_t)bundle, inputs[0].bytes, inputs[1].bytes);
    }
    release_inputs(env, inputs, 2);
    return (jlong)(intptr_t)shrinker;
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(shrinkerNext)(JNIEnv *env, jobject self, jlong shrinker) {
    (void)self;
    return copy_output(env, saul_shrinker_next((SaulShrinker *)(intptr_t)shrinker));
}

JNIEXPORT void JNICALL JNI_METHOD(shrinkerReport)(JNIEnv *env, jobject self, jlong shrinker, jboolean failing) {
    (void)env;
    (void)self;
    saul_shrinker_report((SaulShrinker *)(intptr_t)shrinker, failing == JNI_TRUE);
}

JNIEXPORT jbyteArray JNICALL JNI_METHOD(shrinkerBest)(JNIEnv *env, jobject self, jlong shrinker) {
    (void)self;
    return copy_output(env, saul_shrinker_best((SaulShrinker *)(intptr_t)shrinker));
}

JNIEXPORT void JNICALL JNI_METHOD(shrinkerFree)(JNIEnv *env, jobject self, jlong shrinker) {
    (void)env;
    (void)self;
    saul_shrinker_free((SaulShrinker *)(intptr_t)shrinker);
}

JNIEXPORT void JNICALL JNI_METHOD(bundleFree)(JNIEnv *env, jobject self, jlong bundle) {
    (void)env;
    (void)self;
    saul_bundle_free((SaulBundle *)(intptr_t)bundle);
}

JNIEXPORT jlong JNICALL JNI_METHOD(frontierStart)(JNIEnv *env, jobject self, jint states, jlong work) {
    (void)env; (void)self;
    if (states < 0 || work < 0) return 0;
    return (jlong)(intptr_t)saul_frontier_start((uint32_t)states, (uint64_t)work);
}
JNIEXPORT jboolean JNICALL JNI_METHOD(frontierReserve)(JNIEnv *env, jobject self, jlong frontier, jlong amount) {
    (void)env; (void)self;
    return amount >= 0 && saul_frontier_reserve((SaulFrontier *)(intptr_t)frontier, (uint64_t)amount);
}
JNIEXPORT jbyteArray JNICALL JNI_METHOD(frontierVisit)(JNIEnv *env, jobject self, jlong frontier, jlong parent,
    jbyteArray input, jbyteArray model, jbyteArray host) {
    (void)self;
    Input inputs[] = { {.array=input}, {.array=model}, {.array=host} };
    bool read = read_inputs(env, inputs, 3);
    SaulBytes output = {0};
    if (read) output = saul_frontier_visit((SaulFrontier *)(intptr_t)frontier, (int64_t)parent,
        inputs[0].bytes, inputs[1].bytes, inputs[2].bytes);
    release_inputs(env, inputs, 3);
    return read ? copy_output(env, output) : NULL;
}
JNIEXPORT jlong JNICALL JNI_METHOD(frontierNext)(JNIEnv *env, jobject self, jlong frontier) {
    (void)env; (void)self;
    return (jlong)saul_frontier_next((SaulFrontier *)(intptr_t)frontier);
}
JNIEXPORT jbyteArray JNICALL JNI_METHOD(frontierPath)(JNIEnv *env, jobject self, jlong frontier, jlong node) {
    (void)self;
    return copy_output(env, saul_frontier_path((SaulFrontier *)(intptr_t)frontier, (uint64_t)node));
}
JNIEXPORT void JNICALL JNI_METHOD(frontierFree)(JNIEnv *env, jobject self, jlong frontier) {
    (void)env; (void)self;
    saul_frontier_free((SaulFrontier *)(intptr_t)frontier);
}

JNIEXPORT jlong JNICALL JNI_METHOD(finiteTuplesStart)(JNIEnv *env, jobject self, jbyteArray domain) {
    (void)self;
    Input input = {.array=domain};
    SaulFiniteTuples *tuples = NULL;
    if (read_inputs(env, &input, 1)) tuples = saul_finite_tuples_start(input.bytes);
    release_inputs(env, &input, 1);
    return (jlong)(intptr_t)tuples;
}
JNIEXPORT jbyteArray JNICALL JNI_METHOD(finiteTuplesNext)(JNIEnv *env, jobject self, jlong tuples) {
    (void)self;
    return copy_output(env, saul_finite_tuples_next((SaulFiniteTuples *)(intptr_t)tuples));
}
JNIEXPORT void JNICALL JNI_METHOD(finiteTuplesFree)(JNIEnv *env, jobject self, jlong tuples) {
    (void)env; (void)self;
    saul_finite_tuples_free((SaulFiniteTuples *)(intptr_t)tuples);
}
