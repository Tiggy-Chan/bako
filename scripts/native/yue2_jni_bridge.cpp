#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

#ifdef _OPENMP
#include <omp.h>
#endif

#include "app/cli/args.h"
#include "app/cli/request.h"
#include "engine/framework/audio/wav_writer.h"
#include "engine/framework/runtime/registry.h"
#include "engine/framework/runtime/session.h"

extern int omni_yue2_cli_main(int argc, char** argv);

namespace {
constexpr char kTag[] = "OmniYue2Jni";
constexpr jint kRcCancelled = 4;

struct TtsCancelledException : public std::exception {
    const char* what() const noexcept override { return "tts cancelled"; }
};

struct PipeReaderArgs {
    JavaVM* vm = nullptr;
    jobject callbackGlobal = nullptr;
    jmethodID onBytesMethod = nullptr;
    int readFd = -1;
};

void* PipeReaderThread(void* raw) {
    auto* args = static_cast<PipeReaderArgs*>(raw);
    JNIEnv* env = nullptr;
    bool attached = false;
    if (args->vm != nullptr && args->callbackGlobal != nullptr && args->onBytesMethod != nullptr) {
        if (args->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_EDETACHED) {
            if (args->vm->AttachCurrentThread(&env, nullptr) == JNI_OK) { attached = true; } else { env = nullptr; }
        }
    }
    char buf[4096];
    while (true) {
        ssize_t n = read(args->readFd, buf, sizeof(buf));
        if (n <= 0) break;
        if (env != nullptr && !env->ExceptionCheck()) {
            jbyteArray arr = env->NewByteArray(static_cast<jsize>(n));
            if (arr != nullptr) {
                env->SetByteArrayRegion(arr, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(buf));
                env->CallVoidMethod(args->callbackGlobal, args->onBytesMethod, arr);
                env->DeleteLocalRef(arr);
                if (env->ExceptionCheck()) { env->ExceptionClear(); }
            }
        }
    }
    close(args->readFd);
    if (attached && args->vm != nullptr) { args->vm->DetachCurrentThread(); }
    return nullptr;
}

std::string JStringToStd(JNIEnv* env, jstring s) {
    if (s == nullptr) return "";
    const char* ptr = env->GetStringUTFChars(s, nullptr);
    if (ptr == nullptr) return "";
    std::string out(ptr);
    env->ReleaseStringUTFChars(s, ptr);
    return out;
}

void EnsureWritableWorkEnv(const std::string& dir) {
    if (dir.empty()) return;
    if (chdir(dir.c_str()) != 0) {
        __android_log_print(ANDROID_LOG_WARN, kTag, "chdir(%s) failed", dir.c_str());
    }
    const char* curTmp = getenv("TMPDIR");
    const bool badTmp = (curTmp == nullptr || curTmp[0] == '\0' || std::strncmp(curTmp, "/data/local/tmp", 15) == 0);
    if (badTmp) {
        setenv("TMPDIR", dir.c_str(), 1);
        setenv("TMP", dir.c_str(), 1);
        setenv("TEMP", dir.c_str(), 1);
        setenv("TEMPDIR", dir.c_str(), 1);
        setenv("XDG_CACHE_HOME", dir.c_str(), 1);
    }
    const char* curHome = getenv("HOME");
    if (curHome == nullptr || curHome[0] == '\0' || std::strncmp(curHome, "/data/local/tmp", 15) == 0) {
        setenv("HOME", dir.c_str(), 1);
    }
}

std::mutex gTtsMutex;
std::atomic<bool> gTtsCancelled{false};
std::optional<engine::runtime::ModelRegistry> gTtsRegistry;
std::string gCachedModelKey;
std::unique_ptr<engine::runtime::ILoadedVoiceModel> gCachedModel;
std::string gCachedSessionKey;
std::unique_ptr<engine::runtime::IVoiceTaskSession> gCachedSession;

void EmitLog(JNIEnv* env, jobject callback, jmethodID onLogMethod, const std::string& msg) {
    if (!env || !callback || !onLogMethod || env->ExceptionCheck()) return;
    jstring js = env->NewStringUTF(msg.c_str());
    if (js != nullptr) {
        env->CallVoidMethod(callback, onLogMethod, js);
        env->DeleteLocalRef(js);
        if (env->ExceptionCheck()) env->ExceptionClear();
    } else if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

void EmitPcmChunk(JNIEnv* env, jobject callback, jmethodID onPcmMethod, const std::vector<float>& samples, int sampleRate) {
    if (env == nullptr || callback == nullptr || onPcmMethod == nullptr || samples.empty() || env->ExceptionCheck()) return;
    const jsize n = static_cast<jsize>(samples.size());
    std::vector<jshort> pcm16(static_cast<size_t>(n));
    for (jsize i = 0; i < n; ++i) {
        float v = samples[static_cast<size_t>(i)];
        if (!std::isfinite(v)) v = 0.0f;
        v = std::clamp(v, -1.0f, 1.0f);
        pcm16[static_cast<size_t>(i)] = static_cast<jshort>(std::lrintf(v * 32767.0f));
    }
    jshortArray arr = env->NewShortArray(n);
    if (arr != nullptr) {
        env->SetShortArrayRegion(arr, 0, n, pcm16.data());
        env->CallVoidMethod(callback, onPcmMethod, arr, static_cast<jint>(sampleRate));
        env->DeleteLocalRef(arr);
        if (env->ExceptionCheck()) env->ExceptionClear();
    } else if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

bool ModelSupportsTaskMode(const engine::runtime::ILoadedVoiceModel& model,
                           engine::runtime::VoiceTaskKind task,
                           engine::runtime::RunMode mode) {
    for (const auto& cap : model.capabilities().supported_tasks) {
        if (cap.task == task) {
            for (const auto m : cap.modes) {
                if (m == mode) return true;
            }
        }
    }
    return false;
}

} // namespace

extern "C" {
JNIEXPORT jint JNICALL Java_com_tiggy_bako_engine_NativeEngineBridge_nativeRunYue2(JNIEnv* env, jclass, jobjectArray argsArray, jstring workDir, jobject callback) {
    if (argsArray == nullptr) return 2;
    EnsureWritableWorkEnv(JStringToStd(env, workDir));
    const jsize count = env->GetArrayLength(argsArray);
    std::vector<std::string> storage;
    storage.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(argsArray, i));
        storage.push_back(JStringToStd(env, item));
        if (item != nullptr) env->DeleteLocalRef(item);
    }
    std::vector<char*> argv;
    argv.reserve(storage.size() + 1);
    for (auto& s : storage) argv.push_back(s.data());
    argv.push_back(nullptr);
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        vm = nullptr;
    }
    jobject callbackGlobal = nullptr;
    jmethodID onBytesMethod = nullptr;
    if (callback != nullptr) {
        jclass cbCls = env->GetObjectClass(callback);
        if (cbCls != nullptr) {
            onBytesMethod = env->GetMethodID(cbCls, "onBytes", "([B)V");
            env->DeleteLocalRef(cbCls);
        }
        if (onBytesMethod != nullptr) { callbackGlobal = env->NewGlobalRef(callback); }
    }
    int pipeFds[2] = {-1, -1};
    int savedOut = -1;
    int savedErr = -1;
    pthread_t readerThread{};
    bool readerStarted = false;
    PipeReaderArgs readerArgs{vm, callbackGlobal, onBytesMethod, -1};
    if (pipe(pipeFds) == 0) {
        fflush(stdout); fflush(stderr); savedOut = dup(STDOUT_FILENO); savedErr = dup(STDERR_FILENO); dup2(pipeFds[1], STDOUT_FILENO); dup2(pipeFds[1], STDERR_FILENO); close(pipeFds[1]);
        setvbuf(stdout, nullptr, _IONBF, 0); setvbuf(stderr, nullptr, _IONBF, 0); readerArgs.readFd = pipeFds[0];
        if (pthread_create(&readerThread, nullptr, PipeReaderThread, &readerArgs) == 0) { readerStarted = true; } else { close(pipeFds[0]); }
    }
    int rc = 1;
    try {
        rc = omni_yue2_cli_main(static_cast<int>(storage.size()), argv.data());
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "yue2 exception: %s", e.what()); fprintf(stderr, "yue2 exception: %s\n", e.what()); rc = 1;
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "yue2 unknown exception"); fprintf(stderr, "yue2 unknown exception\n"); rc = 1;
    }
    fflush(stdout); fflush(stderr);
    if (savedOut >= 0) { dup2(savedOut, STDOUT_FILENO); close(savedOut); }
    if (savedErr >= 0) { dup2(savedErr, STDERR_FILENO); close(savedErr); }
    if (readerStarted) { pthread_join(readerThread, nullptr); }
    if (callbackGlobal != nullptr) { env->DeleteGlobalRef(callbackGlobal); }
    return static_cast<jint>(rc);
}

JNIEXPORT jint JNICALL Java_com_tiggy_bako_engine_NativeEngineBridge_nativeRunTtsStream(
    JNIEnv* env, jclass, jobjectArray argsArray, jstring workDir, jstring outWavPath, jobject callback) {
    if (argsArray == nullptr) return 2;
    gTtsCancelled.store(false);
    EnsureWritableWorkEnv(JStringToStd(env, workDir));
    const std::string wavPath = JStringToStd(env, outWavPath);

    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        vm = nullptr;
    }
    jmethodID onPcmMethod = nullptr;
    jmethodID onLogMethod = nullptr;
    jobject callbackGlobal = nullptr;
    if (callback != nullptr) {
        jclass cbCls = env->GetObjectClass(callback);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            cbCls = nullptr;
        }
        if (cbCls != nullptr) {
            onPcmMethod = env->GetMethodID(cbCls, "onPcmChunk", "([SI)V");
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                onPcmMethod = nullptr;
            }
            onLogMethod = env->GetMethodID(cbCls, "onLog", "(Ljava/lang/String;)V");
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                onLogMethod = nullptr;
            }
            env->DeleteLocalRef(cbCls);
        }
        if (onPcmMethod != nullptr || onLogMethod != nullptr) {
            callbackGlobal = env->NewGlobalRef(callback);
        }
    }
    struct CallbackGlobalGuard {
        JNIEnv* env;
        jobject ref;
        ~CallbackGlobalGuard() {
            if (env != nullptr && ref != nullptr) {
                env->DeleteGlobalRef(ref);
            }
        }
    } callbackGuard{env, callbackGlobal};

    const jsize count = env->GetArrayLength(argsArray);
    std::vector<std::string> storage;
    storage.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jstring>(env->GetObjectArrayElement(argsArray, i));
        storage.push_back(JStringToStd(env, item));
        if (item != nullptr) env->DeleteLocalRef(item);
    }
    std::vector<char*> argv;
    argv.reserve(storage.size() + 1);
    for (auto& s : storage) argv.push_back(s.data());
    argv.push_back(nullptr);
    const int argc = static_cast<int>(storage.size());

    std::lock_guard<std::mutex> lock(gTtsMutex);
    try {
        using namespace minitts::cli;
        if (!gTtsRegistry.has_value()) {
            gTtsRegistry = engine::runtime::make_default_registry(std::nullopt);
        }
        const auto modelArg = find_arg(argc, argv.data(), "--model");
        const auto taskArg = find_arg(argc, argv.data(), "--task");
        if (!modelArg || !taskArg) {
            EmitLog(env, callbackGlobal, onLogMethod, "missing required --model or --task");
            return 2;
        }
        const auto familyArg = find_arg(argc, argv.data(), "--family");
        const auto modeArg = find_arg(argc, argv.data(), "--mode").value_or("offline");
        const auto backendArg = find_arg(argc, argv.data(), "--backend").value_or("cpu");
        const int threads = std::clamp(parse_int_arg(argc, argv.data(), "--threads", 6), 1, 8);
#ifdef _OPENMP
        omp_set_num_threads(threads);
#endif
        const std::string modelKey = *modelArg + "|" + familyArg.value_or("");
        if (!gCachedModel || gCachedModelKey != modelKey) {
            EmitLog(env, callbackGlobal, onLogMethod, "stage:loading");
            gCachedSession.reset();
            gCachedSessionKey.clear();
            gCachedModel.reset();
            gCachedModelKey.clear();
            engine::runtime::ModelLoadRequest loadReq;
            loadReq.model_path = std::filesystem::path(*modelArg);
            if (familyArg) loadReq.family_hint = *familyArg;
            loadReq.options = collect_key_value_args(argc, argv.data(), "--load-option");
            gCachedModel = gTtsRegistry->load(loadReq);
            gCachedModelKey = modelKey;
        } else {
            EmitLog(env, callbackGlobal, onLogMethod, "stage:warm_hit");
        }
        if (gTtsCancelled.load()) return kRcCancelled;

        const auto taskKind = engine::runtime::parse_voice_task_kind(*taskArg);
        auto runMode = engine::runtime::parse_run_mode(modeArg);
        if (runMode == engine::runtime::RunMode::Streaming && !ModelSupportsTaskMode(*gCachedModel, taskKind, runMode)) {
            runMode = engine::runtime::RunMode::Offline;
        }
        auto sessionOptsMap = collect_key_value_args(argc, argv.data(), "--session-option");
        std::map<std::string, std::string> sortedOpts(sessionOptsMap.begin(), sessionOptsMap.end());
        std::ostringstream sk;
        sk << modelKey << "|" << *taskArg << "|" << (runMode == engine::runtime::RunMode::Streaming ? "stream" : "off")
           << "|" << backendArg << "|" << threads;
        for (const auto& kv : sortedOpts) sk << "|" << kv.first << "=" << kv.second;
        const std::string sessionKey = sk.str();

        if (!gCachedSession || gCachedSessionKey != sessionKey) {
            gCachedSession.reset();
            gCachedSessionKey.clear();
            engine::runtime::SessionOptions sOpts;
            sOpts.backend.type = parse_backend(backendArg);
            sOpts.backend.device = 0;
            sOpts.backend.threads = threads;
            sOpts.options = std::move(sessionOptsMap);
            gCachedSession = gCachedModel->create_task_session(engine::runtime::TaskSpec{taskKind, runMode}, sOpts);
            gCachedSessionKey = sessionKey;
        }
        if (gTtsCancelled.load()) return kRcCancelled;

        auto request = build_request_from_cli(argc, argv.data());
        gCachedSession->prepare(engine::runtime::build_preparation_request(request));
        EmitLog(env, callbackGlobal, onLogMethod, "stage:synthesizing");

        engine::runtime::TaskResult result;
        if (runMode == engine::runtime::RunMode::Streaming) {
            auto* streaming = dynamic_cast<engine::runtime::IStreamingVoiceTaskSession*>(gCachedSession.get());
            if (streaming == nullptr) {
                throw std::runtime_error("streaming session unavailable");
            }
            struct SinkGuard {
                engine::runtime::IStreamingVoiceTaskSession* s;
                ~SinkGuard() { if (s) s->set_stream_event_sink({}); }
            } guard{streaming};
            streaming->set_stream_event_sink([&](const engine::runtime::StreamEvent& ev) {
                if (gTtsCancelled.load()) throw TtsCancelledException{};
                if (ev.audio_output.has_value() && !ev.audio_output->samples.empty() &&
                    vm != nullptr && callbackGlobal != nullptr && onPcmMethod != nullptr) {
                    JNIEnv* cbEnv = nullptr;
                    bool attached = false;
                    const jint envRc = vm->GetEnv(reinterpret_cast<void**>(&cbEnv), JNI_VERSION_1_6);
                    if (envRc == JNI_EDETACHED) {
                        if (vm->AttachCurrentThread(&cbEnv, nullptr) == JNI_OK) {
                            attached = true;
                        } else {
                            cbEnv = nullptr;
                        }
                    } else if (envRc != JNI_OK) {
                        cbEnv = nullptr;
                    }
                    if (cbEnv != nullptr) {
                        struct DetachGuard {
                            JavaVM* jvm;
                            bool shouldDetach;
                            ~DetachGuard() {
                                if (shouldDetach && jvm != nullptr) {
                                    jvm->DetachCurrentThread();
                                }
                            }
                        } detachGuard{vm, attached};
                        EmitPcmChunk(cbEnv, callbackGlobal, onPcmMethod, ev.audio_output->samples, ev.audio_output->sample_rate);
                    }
                }
            });
            streaming->start_stream(request);
            result = streaming->finalize();
        } else {
            auto* offline = dynamic_cast<engine::runtime::IOfflineVoiceTaskSession*>(gCachedSession.get());
            if (offline == nullptr) {
                throw std::runtime_error("offline session unavailable");
            }
            result = offline->run(request);
            if (gTtsCancelled.load()) return kRcCancelled;
            if (result.audio_output.has_value() && !result.audio_output->samples.empty()) {
                EmitPcmChunk(env, callbackGlobal, onPcmMethod, result.audio_output->samples, result.audio_output->sample_rate);
            }
        }

        if (gTtsCancelled.load()) return kRcCancelled;
        if (!result.audio_output.has_value() || result.audio_output->samples.empty()) {
            EmitLog(env, callbackGlobal, onLogMethod, "engine produced empty audio output");
            return 1;
        }
        if (!wavPath.empty()) {
            engine::audio::write_pcm16_wav(
                std::filesystem::path(wavPath),
                result.audio_output->sample_rate,
                result.audio_output->channels,
                result.audio_output->samples);
        }
        EmitLog(env, callbackGlobal, onLogMethod, "stage:done");
        return 0;
    } catch (const TtsCancelledException&) {
        return kRcCancelled;
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "tts stream exception: %s", e.what());
        EmitLog(env, callbackGlobal, onLogMethod, e.what());
        return 1;
    } catch (...) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "tts stream unknown exception");
        EmitLog(env, callbackGlobal, onLogMethod, "unknown native tts error");
        return 1;
    }
}

JNIEXPORT void JNICALL Java_com_tiggy_bako_engine_NativeEngineBridge_nativeCancelTts(JNIEnv*, jclass) {
    gTtsCancelled.store(true);
}

JNIEXPORT void JNICALL Java_com_tiggy_bako_engine_NativeEngineBridge_nativeUnloadTtsSession(JNIEnv*, jclass) {
    gTtsCancelled.store(true);
    std::lock_guard<std::mutex> lock(gTtsMutex);
    gCachedSession.reset();
    gCachedSessionKey.clear();
    gCachedModel.reset();
    gCachedModelKey.clear();
    __android_log_print(ANDROID_LOG_INFO, kTag, "Unloaded warm TTS session and model");
}
} // extern "C"
