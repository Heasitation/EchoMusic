#include <jni.h>
#include <oboe/Oboe.h>
#include <atomic>
#include <algorithm>
#include <cstring>
#include <vector>

using namespace oboe;
namespace {
// Media3 is the sole writer. The real-time callback only consumes interleaved
// samples from the ring, never calls Java, blocks, or allocates.
struct Queue final : AudioStreamDataCallback, AudioStreamErrorCallback {
    const int channels;
    std::vector<int16_t> pcm;
    std::atomic<uint64_t> read{0}, written{0};
    std::atomic<float> volume{1.f};
    std::atomic<bool> failed{false};

    Queue(int hz, int n) : channels(n), pcm((hz / 5) * n) {}
    bool onError(AudioStream*, Result) override {
        failed.store(true);
        return true; // Stream is closed by the playback thread.
    }
    int push(const uint8_t* data, int bytes) {
        const auto start = written.load();
        const size_t free = pcm.size() - (start - read.load());
        size_t count = std::min(free, bytes / sizeof(int16_t));
        count -= count % channels;
        const size_t offset = start % pcm.size(), first = std::min(count, pcm.size() - offset);
        memcpy(pcm.data() + offset, data, first * 2);
        memcpy(pcm.data(), data + first * 2, (count - first) * 2);
        written.store(start + count);
        return count * 2;
    }
    DataCallbackResult onAudioReady(AudioStream*, void* data, int32_t frames) override {
        auto* out = static_cast<int16_t*>(data);
        const size_t total = frames * channels;
        const uint64_t start = read.load();
        const size_t count = std::min<uint64_t>(total, written.load() - start);
        const size_t offset = start % pcm.size(), first = std::min(count, pcm.size() - offset);
        memcpy(out, pcm.data() + offset, first * 2);
        memcpy(out + first, pcm.data(), (count - first) * 2);
        memset(out + count, 0, (total - count) * 2);
        const auto gain = volume.load();
        if (gain != 1.f) for (size_t i = 0; i < count; ++i) out[i] = int16_t(out[i] * gain);
        read.store(start + count);
        return DataCallbackResult::Continue;
    }
};
struct Output {
    std::shared_ptr<Queue> queue;
    std::shared_ptr<AudioStream> stream;
    ~Output() {
        if (stream) {
            stream->requestStop();
            stream->close();
        }
    }
};
Output* handle(jlong ptr) { return reinterpret_cast<Output*>(ptr); }
}

#define ENGINE(name) extern "C" JNIEXPORT name JNICALL
#define FN(method) Java_app_echobay_music_NativeAudio_##method
ENGINE(jlong) FN(open)(JNIEnv*, jobject, jint hz, jint channels, jboolean legacy, jboolean exclusive) {
    if (hz < 8000 || hz > 192000 || channels < 1 || channels > 2) return 0;
    auto output = std::make_unique<Output>();
    auto q = output->queue = std::make_shared<Queue>(hz, channels);
    auto api = legacy ? AudioApi::OpenSLES : AudioApi::AAudio;
    AudioStreamBuilder builder;
    builder.setAudioApi(api)->setFormat(AudioFormat::I16)->setSampleRate(hz)
        ->setChannelCount(channels)->setUsage(Usage::Media)->setContentType(ContentType::Music)
        ->setSharingMode(exclusive ? SharingMode::Exclusive : SharingMode::Shared)
        ->setPerformanceMode(exclusive ? PerformanceMode::LowLatency : PerformanceMode::None)
        ->setDataCallback(q)->setErrorCallback(q);
    auto& stream = output->stream;
    if (builder.openStream(stream) != Result::OK || !stream ||
        stream->getAudioApi() != api || stream->getFormat() != AudioFormat::I16 ||
        stream->getChannelCount() != channels || stream->getSampleRate() != hz ||
        (exclusive && stream->getSharingMode() != SharingMode::Exclusive)) return 0;
    return reinterpret_cast<jlong>(output.release());
}
ENGINE(jint) FN(write)(JNIEnv* env, jobject, jlong ptr, jobject buffer, jint pos, jint count) {
    auto& q = *handle(ptr)->queue;
    auto data = static_cast<uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (q.failed.load() || !data || pos < 0 || count <= 0 ||
        jlong(pos) + count > env->GetDirectBufferCapacity(buffer)) return -1;
    return q.push(data + pos, count);
}
ENGINE(jlong) FN(consumed)(JNIEnv*, jobject, jlong ptr) {
    auto& q = *handle(ptr)->queue;
    if (q.failed.load()) return -1;
    return q.read.load() / q.channels;
}
ENGINE(jint) FN(device)(JNIEnv*, jobject, jlong ptr) { return handle(ptr)->stream->getDeviceId(); }
ENGINE(jint) FN(bufferSize)(JNIEnv*, jobject, jlong ptr) { return handle(ptr)->stream->getBufferSizeInFrames(); }
ENGINE(void) FN(volume)(JNIEnv*, jobject, jlong ptr, jfloat gain) { handle(ptr)->queue->volume.store(gain); }
ENGINE(void) FN(playing)(JNIEnv*, jobject, jlong ptr, jboolean play) {
    auto& output = *handle(ptr);
    auto result = play ? output.stream->requestStart() : output.stream->requestPause();
    if (result != Result::OK) output.queue->failed.store(true);
}
ENGINE(void) FN(close)(JNIEnv*, jobject, jlong ptr) { delete handle(ptr); }
