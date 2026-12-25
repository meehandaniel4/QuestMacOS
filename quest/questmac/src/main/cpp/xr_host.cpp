// OpenXR session with passthrough, compositor layers, hands and controllers.
// Monitors are Android Surface layers: MediaCodec writes to them directly, so video
// skips our renderer and is sampled once, by the compositor. That keeps text sharp.
// Panels, the pointer dot and other drawings are image layers uploaded from bitmaps.
// Policy lives in Kotlin (see XrHost.kt); this file only talks to OpenXR.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/log.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <cassert>
#include <cmath>
#include <cstddef>
#include <cstring>
#include <functional>
#include <map>
#include <mutex>
#include <set>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "QuestMac", __VA_ARGS__)

namespace {

// BEGIN color
// Bitmaps are premultiplied sRGB. The panel texture is sRGB, so the GPU decodes what we store
// to linear light, and the layer blends premultiplied. A texel must therefore hold the sRGB
// encoding of (linear color * alpha). Storing the premultiplied sRGB value as it is darkens
// every translucent pixel, which made clear glass look like smoked glass.
namespace color {
float ToLinear(float s) { return s <= 0.04045f ? s / 12.92f : std::pow((s + 0.055f) / 1.055f, 2.4f); }
float ToSrgb(float l) { return l <= 0.0031308f ? l * 12.92f : 1.055f * std::pow(l, 1 / 2.4f) - 0.055f; }

// Premultiplied sRGB value c (0-255) at alpha a (0-255) to the value the texture holds.
uint8_t Texel(int c, int a) {
    if (a == 0) return 0;
    const float unpremultiplied = std::min(1.0f, static_cast<float>(c) / a);
    const float alpha = a / 255.0f;
    return static_cast<uint8_t>(std::lround(ToSrgb(ToLinear(unpremultiplied) * alpha) * 255.0f));
}
}  // namespace color
// END color

// Texel values for every (alpha, value) pair, built once on the first panel upload.
uint8_t g_texel[256][256];
std::once_flag g_texelOnce;

void BuildTexels() {
    for (int a = 0; a < 256; ++a)
        for (int c = 0; c < 256; ++c) g_texel[a][c] = color::Texel(c, a);
    // Opaque pixels must come out unchanged. The round trip is exact, so this always holds;
    // the check only runs in debug builds.
    for (int c = 0; c < 256; ++c) assert(g_texel[255][c] == c);
}

JavaVM* g_vm = nullptr;
std::thread g_thread;
std::atomic<bool> g_quit{false};

struct Placement {
    bool visible = false;
    XrPosef pose{{0, 0, 0, 1}, {0, 0, 0}};
    float width = 0, height = 0;
    int order = 0;
};

struct Layer {
    XrSwapchain swapchain = XR_NULL_HANDLE;
    int32_t width = 0, height = 0;
    std::vector<GLuint> textures;  // empty for Surface layers
    bool ready = false;
};

// Gives a swapchain image back to the compositor however the drawing ended.
struct ImageRelease {
    XrSwapchain swapchain;
    ~ImageRelease() { xrReleaseSwapchainImage(swapchain, nullptr); }
};

// Shared with Kotlin threads.
std::mutex g_lock;
std::map<int, Placement> g_placements;
std::vector<std::function<void(class XrApp&)>> g_commands;
bool g_running = false;                 // the XR thread accepts commands; guarded by g_lock
std::multiset<int> g_unstarted;         // anchor requests queued but not yet run; guarded by g_lock

constexpr int kNoRequest = -1;

// Queues work for the XR thread. False once that thread has ended, so the caller answers itself.
bool Post(std::function<void(XrApp&)> f, int request = kNoRequest) {
    std::lock_guard<std::mutex> l(g_lock);
    if (!g_running) return false;
    if (request != kNoRequest) g_unstarted.insert(request);
    g_commands.push_back(std::move(f));
    return true;
}

void Started(int request) {
    std::lock_guard<std::mutex> l(g_lock);
    auto it = g_unstarted.find(request);
    if (it != g_unstarted.end()) g_unstarted.erase(it);
}

// Calls a Kotlin method on the host object. Used from the XR thread and from Kotlin threads.
template <typename... A> void CallHost(JNIEnv* env, jobject host, const char* name, const char* sig, A... args) {
    jclass c = env->GetObjectClass(host);
    env->CallVoidMethod(host, env->GetMethodID(c, name, sig), args...);
    if (env->ExceptionCheck()) { env->ExceptionDescribe(); env->ExceptionClear(); }
    env->DeleteLocalRef(c);
}

// Answers an anchor request. A null uuid means it failed or was not found.
void AnswerHost(JNIEnv* env, jobject host, int request, const std::string* uuid) {
    jstring text = uuid ? env->NewStringUTF(uuid->c_str()) : nullptr;
    CallHost(env, host, "onAnchor", "(ILjava/lang/String;)V", static_cast<jint>(request), text);
    if (text) env->DeleteLocalRef(text);
}

std::string JavaString(JNIEnv* env, jstring s) {
    const char* c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

template <typename F> F TryProc(XrInstance instance, const char* name) {
    PFN_xrVoidFunction f = nullptr;
    if (XR_FAILED(xrGetInstanceProcAddr(instance, name, &f))) return nullptr;
    return reinterpret_cast<F>(f);
}

// Accepts 32 hex digits in either case; UuidText writes them in lower case.
bool ParseUuid(const std::string& text, XrUuidEXT& out) {
    if (text.size() != 2 * XR_UUID_SIZE) return false;
    for (size_t i = 0; i < XR_UUID_SIZE; ++i) {
        int v[2] = {0, 0};
        for (int k = 0; k < 2; ++k) {
            const char c = text[2 * i + k];
            if (c >= '0' && c <= '9') v[k] = c - '0';
            else if (c >= 'a' && c <= 'f') v[k] = c - 'a' + 10;
            else if (c >= 'A' && c <= 'F') v[k] = c - 'A' + 10;
            else return false;
        }
        out.data[i] = static_cast<uint8_t>(v[0] * 16 + v[1]);
    }
    return true;
}

std::string UuidText(const XrUuidEXT& u) {
    static const char hex[] = "0123456789abcdef";
    std::string s;
    for (uint8_t b : u.data) { s += hex[b >> 4]; s += hex[b & 15]; }
    return s;
}

constexpr uint32_t kMaxResults = 4;
constexpr XrDuration kTimeout = 5000000000;  // 5 s, for queries and component changes

// Spatial anchors: poses the headset keeps across restarts (XR_FB_spatial_entity, _storage and
// _query). Every step is an async request that a runtime event finishes, so nothing waits.
// Each request is answered exactly once: a new anchor when it can be located, a found one when
// it can be located, and null for everything that fails or never returns.
class Anchors {
public:
    using Answer = std::function<void(int request, const std::string* uuid)>;
    using Say = std::function<void(const std::string& text)>;

    // Without the extensions (supported is false) every request is answered null.
    void Setup(XrInstance instance, XrSession session, XrSpace room, bool supported, Answer answer, Say say) {
        session_ = session;
        room_ = room;
        answer_ = std::move(answer);
        say_ = std::move(say);
        create_ = TryProc<PFN_xrCreateSpatialAnchorFB>(instance, "xrCreateSpatialAnchorFB");
        setStatus_ = TryProc<PFN_xrSetSpaceComponentStatusFB>(instance, "xrSetSpaceComponentStatusFB");
        save_ = TryProc<PFN_xrSaveSpaceFB>(instance, "xrSaveSpaceFB");
        erase_ = TryProc<PFN_xrEraseSpaceFB>(instance, "xrEraseSpaceFB");
        query_ = TryProc<PFN_xrQuerySpacesFB>(instance, "xrQuerySpacesFB");
        retrieve_ = TryProc<PFN_xrRetrieveSpaceQueryResultsFB>(instance, "xrRetrieveSpaceQueryResultsFB");
        enabled_ = supported && create_ && setStatus_ && save_ && erase_ && query_ && retrieve_;
    }

    // The newest anchor created or found, or XR_NULL_HANDLE.
    XrSpace current() const { return current_; }

    void Create(int request, const XrPosef& pose, XrTime time) {
        Job j;
        j.request = request;
        if (!enabled_) { Reply(j, nullptr); return; }
        XrSpatialAnchorCreateInfoFB info{XR_TYPE_SPATIAL_ANCHOR_CREATE_INFO_FB};
        info.space = room_;
        info.poseInSpace = pose;
        info.time = time;
        XrAsyncRequestIdFB id = 0;
        if (XR_FAILED(create_(session_, &info, &id))) { say_("Could not start an anchor."); Reply(j, nullptr); return; }
        j.wait = Wait::Created;
        jobs_[id] = j;
    }

    void Find(int request, const std::string& text) {
        Job j;
        j.request = request;
        if (!enabled_ || !ParseUuid(text, j.uuid) || !Query(j)) Reply(j, nullptr);
    }

    void Erase(const std::string& text) {
        Job j;
        j.erase = true;
        if (enabled_ && ParseUuid(text, j.uuid)) Query(j);
    }

    void OnEvent(const XrEventDataBuffer& ev) {
        switch (ev.type) {
            case XR_TYPE_EVENT_DATA_SPATIAL_ANCHOR_CREATE_COMPLETE_FB:
                Created(*reinterpret_cast<const XrEventDataSpatialAnchorCreateCompleteFB*>(&ev));
                break;
            case XR_TYPE_EVENT_DATA_SPACE_SET_STATUS_COMPLETE_FB:
                StatusSet(*reinterpret_cast<const XrEventDataSpaceSetStatusCompleteFB*>(&ev));
                break;
            case XR_TYPE_EVENT_DATA_SPACE_SAVE_COMPLETE_FB:
                Saved(*reinterpret_cast<const XrEventDataSpaceSaveCompleteFB*>(&ev));
                break;
            case XR_TYPE_EVENT_DATA_SPACE_ERASE_COMPLETE_FB:
                Erased(*reinterpret_cast<const XrEventDataSpaceEraseCompleteFB*>(&ev));
                break;
            case XR_TYPE_EVENT_DATA_SPACE_QUERY_RESULTS_AVAILABLE_FB:
                Results(reinterpret_cast<const XrEventDataSpaceQueryResultsAvailableFB*>(&ev)->requestId);
                break;
            case XR_TYPE_EVENT_DATA_SPACE_QUERY_COMPLETE_FB:
                QueryDone(*reinterpret_cast<const XrEventDataSpaceQueryCompleteFB*>(&ev));
                break;
            default:
                break;
        }
    }

    // Answers everything still waiting. Called once, on the XR thread, as the session ends.
    void Shutdown() {
        for (auto& entry : jobs_) Reply(entry.second, nullptr);
        jobs_.clear();
        enabled_ = false;
    }

private:
    enum class Wait { Created, Locatable, Storable, Saved, Query, Erasable, Erased };

    struct Job {
        Wait wait = Wait::Created;
        int request = kNoRequest;  // the request still to answer; kNoRequest once answered or for erasing
        bool save = false;         // keep the anchor after it is located
        bool erase = false;        // a query for erasing rather than for finding
        XrSpace space = XR_NULL_HANDLE;
        XrUuidEXT uuid{};
    };

    // Answers the request once. Text is plain English because Kotlin may show it.
    void Reply(Job& j, const std::string* uuid) {
        if (j.request == kNoRequest) return;
        answer_(j.request, uuid);
        j.request = kNoRequest;
    }

    // A request that cannot finish: the caller hears null and the space is released.
    void Drop(Job& j) {
        Reply(j, nullptr);
        Free(j.space);
    }

    // The runtime may hand out the same space twice, so the anchor in use is never destroyed here.
    void Free(XrSpace space) {
        if (space != XR_NULL_HANDLE && space != current_) xrDestroySpace(space);
    }

    bool Take(uint64_t id, Wait wait, Job& j) {
        auto it = jobs_.find(id);
        if (it == jobs_.end() || it->second.wait != wait) return false;
        j = it->second;
        jobs_.erase(it);
        return true;
    }

    // Starts a query for the anchor with this uuid in local storage. Results arrive as events.
    bool Query(Job j) {
        XrSpaceUuidFilterInfoFB byUuid{XR_TYPE_SPACE_UUID_FILTER_INFO_FB};
        byUuid.uuidCount = 1;
        byUuid.uuids = &j.uuid;  // read by the call only
        XrSpaceStorageLocationFilterInfoFB local{XR_TYPE_SPACE_STORAGE_LOCATION_FILTER_INFO_FB};
        local.location = XR_SPACE_STORAGE_LOCATION_LOCAL_FB;
        byUuid.next = &local;
        XrSpaceQueryInfoFB info{XR_TYPE_SPACE_QUERY_INFO_FB};
        info.queryAction = XR_SPACE_QUERY_ACTION_LOAD_FB;
        info.maxResultCount = kMaxResults;
        info.timeout = kTimeout;
        info.filter = reinterpret_cast<const XrSpaceFilterInfoBaseHeaderFB*>(&byUuid);
        XrAsyncRequestIdFB id = 0;
        if (XR_FAILED(query_(session_, reinterpret_cast<const XrSpaceQueryInfoBaseHeaderFB*>(&info), &id))) return false;
        j.wait = Wait::Query;
        jobs_[id] = j;
        return true;
    }

    // Turns a component on for the job's space. If it is already on, the job carries on at once.
    bool Enable(Job j, XrSpaceComponentTypeFB type, Wait wait) {
        XrSpaceComponentStatusSetInfoFB info{XR_TYPE_SPACE_COMPONENT_STATUS_SET_INFO_FB};
        info.componentType = type;
        info.enabled = XR_TRUE;
        info.timeout = kTimeout;
        XrAsyncRequestIdFB id = 0;
        const XrResult r = setStatus_(j.space, &info, &id);
        if (r == XR_ERROR_SPACE_COMPONENT_STATUS_ALREADY_SET_FB) { Proceed(j, wait); return true; }
        if (XR_FAILED(r)) return false;
        j.wait = wait;
        jobs_[id] = j;
        return true;
    }

    void Proceed(Job j, Wait done) {
        if (done == Wait::Locatable) Located(j);
        else if (done == Wait::Storable) Store(j);
        else if (done == Wait::Erasable) EraseNow(j);
    }

    // The anchor can be located: it becomes the current one, and the request gets its uuid.
    void Located(Job j) {
        if (current_ != j.space) {
            if (current_ != XR_NULL_HANDLE) xrDestroySpace(current_);
            current_ = j.space;
        }
        const std::string text = UuidText(j.uuid);
        Reply(j, &text);
        if (j.save && !Enable(j, XR_SPACE_COMPONENT_TYPE_STORABLE_FB, Wait::Storable))
            say_("Could not keep the anchor for the next session.");
    }

    void Store(Job j) {
        XrSpaceSaveInfoFB info{XR_TYPE_SPACE_SAVE_INFO_FB};
        info.space = j.space;
        info.location = XR_SPACE_STORAGE_LOCATION_LOCAL_FB;
        info.persistenceMode = XR_SPACE_PERSISTENCE_MODE_INDEFINITE_FB;
        XrAsyncRequestIdFB id = 0;
        if (XR_FAILED(save_(session_, &info, &id))) { say_("Could not save the anchor for the next session."); return; }
        j.wait = Wait::Saved;
        jobs_[id] = j;
    }

    void Created(const XrEventDataSpatialAnchorCreateCompleteFB& e) {
        Job j;
        if (!Take(e.requestId, Wait::Created, j)) return;
        if (XR_FAILED(e.result) || e.space == XR_NULL_HANDLE) { say_("Could not create the anchor."); Reply(j, nullptr); return; }
        j.space = e.space;
        j.uuid = e.uuid;
        j.save = true;
        if (!Enable(j, XR_SPACE_COMPONENT_TYPE_LOCATABLE_FB, Wait::Locatable)) Drop(j);
    }

    void StatusSet(const XrEventDataSpaceSetStatusCompleteFB& e) {
        Job j;
        if (Take(e.requestId, Wait::Locatable, j)) {
            if (XR_FAILED(e.result)) Drop(j);
            else Proceed(j, Wait::Locatable);
        } else if (Take(e.requestId, Wait::Storable, j)) {
            if (XR_FAILED(e.result)) say_("Could not keep the anchor for the next session.");
            else Proceed(j, Wait::Storable);
        } else if (Take(e.requestId, Wait::Erasable, j)) {
            if (XR_FAILED(e.result)) { say_("Could not erase an anchor."); Free(j.space); }
            else Proceed(j, Wait::Erasable);
        }
    }

    void Saved(const XrEventDataSpaceSaveCompleteFB& e) {
        Job j;
        if (Take(e.requestId, Wait::Saved, j) && XR_FAILED(e.result))
            say_("The anchor was not saved, so it will not survive a restart.");
    }

    // A query result came back: the first match is the anchor, the rest are released.
    void Results(XrAsyncRequestIdFB id) {
        Job j;
        if (!Take(id, Wait::Query, j)) return;
        XrSpaceQueryResultFB found[kMaxResults] = {};
        XrSpaceQueryResultsFB out{XR_TYPE_SPACE_QUERY_RESULTS_FB};
        out.resultCapacityInput = kMaxResults;
        out.results = found;
        const bool ok = XR_SUCCEEDED(retrieve_(session_, id, &out));
        const uint32_t count = ok ? std::min(out.resultCountOutput, kMaxResults) : 0;
        if (count == 0) { Reply(j, nullptr); return; }
        if (j.erase) {
            for (uint32_t i = 0; i < count; ++i) EraseFound(found[i]);
            return;
        }
        for (uint32_t i = 1; i < count; ++i) Free(found[i].space);
        j.space = found[0].space;
        j.uuid = found[0].uuid;
        j.save = false;
        if (!Enable(j, XR_SPACE_COMPONENT_TYPE_LOCATABLE_FB, Wait::Locatable)) Drop(j);
    }

    // Storage calls need the storable component, which a loaded anchor may not have on yet.
    void EraseFound(const XrSpaceQueryResultFB& r) {
        Job j;
        j.space = r.space;
        j.uuid = r.uuid;
        if (!Enable(j, XR_SPACE_COMPONENT_TYPE_STORABLE_FB, Wait::Erasable)) { say_("Could not erase an anchor."); Free(j.space); }
    }

    void EraseNow(Job j) {
        XrSpaceEraseInfoFB info{XR_TYPE_SPACE_ERASE_INFO_FB};
        info.space = j.space;
        info.location = XR_SPACE_STORAGE_LOCATION_LOCAL_FB;
        XrAsyncRequestIdFB id = 0;
        if (XR_FAILED(erase_(session_, &info, &id))) { say_("Could not erase an anchor."); Free(j.space); return; }
        j.wait = Wait::Erased;
        jobs_[id] = j;
    }

    // Complete without results: nothing matched, so the request gets null.
    void QueryDone(const XrEventDataSpaceQueryCompleteFB& e) {
        Job j;
        if (Take(e.requestId, Wait::Query, j)) Reply(j, nullptr);
    }

    void Erased(const XrEventDataSpaceEraseCompleteFB& e) {
        Job j;
        if (!Take(e.requestId, Wait::Erased, j)) return;
        if (XR_FAILED(e.result)) say_("Could not erase an anchor.");
        Free(j.space);
    }

    bool enabled_ = false;
    XrSession session_ = XR_NULL_HANDLE;
    XrSpace room_ = XR_NULL_HANDLE, current_ = XR_NULL_HANDLE;
    Answer answer_;
    Say say_;
    std::map<uint64_t, Job> jobs_;  // by async request id; events find their job here
    PFN_xrCreateSpatialAnchorFB create_ = nullptr;
    PFN_xrSetSpaceComponentStatusFB setStatus_ = nullptr;
    PFN_xrSaveSpaceFB save_ = nullptr;
    PFN_xrEraseSpaceFB erase_ = nullptr;
    PFN_xrQuerySpacesFB query_ = nullptr;
    PFN_xrRetrieveSpaceQueryResultsFB retrieve_ = nullptr;
};

// Layer budget of the compositor, passthrough included.
constexpr size_t kMaxLayers = 16;
constexpr size_t kMaxQuads = kMaxLayers - 1;

// Hand and frame layout, shared with XrHost.onFrame in Kotlin.
constexpr int kHandFloats = 14, kAnchorAt = 9 + 2 * kHandFloats, kFrameFloats = kAnchorAt + 8;

class XrApp {
public:
    XrApp(JNIEnv* env, jobject host, jobject activity) : env_(env), host_(host), activity_(activity) {}
    ~XrApp() { Destroy(); }

    void Run() {
        CreateInstance();
        CreateEgl();
        CreateSession();
        CreatePassthrough();
        CreateInput();
        frameArray_ = static_cast<jfloatArray>(env_->NewGlobalRef(env_->NewFloatArray(kFrameFloats)));
        Call("onReady", "()V");
        while (!g_quit || running_) {
            if (g_quit && running_ && !exitRequested_) { xrRequestExitSession(session_); exitRequested_ = true; }
            if (!PollEvents()) break;
            RunCommands();
            if (running_) Frame();
            else if (g_quit) break;
            else std::this_thread::sleep_for(std::chrono::milliseconds(20));
        }
    }

    // A surface the decoder writes into. If the headset cannot make one, Kotlin hears why.
    void CreateSurfaceLayer(int id, int32_t w, int32_t h) {
        DestroyLayer(id);
        Layer l;
        l.width = w; l.height = h; l.ready = true;
        // For Surface swapchains the spec wants format and all counts left at zero.
        XrSwapchainCreateInfo ci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
        ci.usageFlags = XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT;
        ci.width = static_cast<uint32_t>(w);
        ci.height = static_cast<uint32_t>(h);
        jobject surface = nullptr;
        auto create = TryProc<PFN_xrCreateSwapchainAndroidSurfaceKHR>(instance_, "xrCreateSwapchainAndroidSurfaceKHR");
        if (!create || XR_FAILED(create(session_, &ci, &l.swapchain, &surface))) {
            SurfaceFailed(id, "This headset could not make a picture surface for a monitor.");
            return;
        }
        layers_[id] = l;
        Call("onSurface", "(ILandroid/view/Surface;)V", static_cast<jint>(id), surface);
        // Quest's runtime hands out a global reference that it keeps for itself; only a local one is ours to free.
        if (env_->GetObjectRefType(surface) == JNILocalRefType) env_->DeleteLocalRef(surface);
    }

    void Upload(int id, int32_t w, int32_t h, const std::vector<uint8_t>& rgba) {
        try {
            UploadPixels(id, w, h, rgba);
        } catch (const std::runtime_error& e) {
            // Drop the panel rather than keep a broken picture; the next upload starts again.
            Note(std::string("Could not draw a panel: ") + e.what());
            DestroyLayer(id);
        }
    }

    void DestroyLayer(int id) {
        auto it = layers_.find(id);
        if (it == layers_.end()) return;
        xrDestroySwapchain(it->second.swapchain);
        layers_.erase(it);
    }

    void CreateAnchor(int request, const XrPosef& pose) { anchors_.Create(request, pose, predicted_); }
    void FindAnchor(int request, const std::string& uuid) { anchors_.Find(request, uuid); }
    void EraseAnchor(const std::string& uuid) { anchors_.Erase(uuid); }

private:
    void RunCommands() {
        std::vector<std::function<void(XrApp&)>> todo;
        { std::lock_guard<std::mutex> l(g_lock); todo.swap(g_commands); }
        for (auto& f : todo) f(*this);
    }

    void Check(XrResult r, const char* what) {
        if (XR_SUCCEEDED(r)) return;
        char name[XR_MAX_RESULT_STRING_SIZE] = "unknown";
        if (instance_) xrResultToString(instance_, r, name);
        throw std::runtime_error(std::string(what) + " failed: " + name + " (" + std::to_string(r) + ")");
    }

    template <typename F> F Proc(const char* name) {
        PFN_xrVoidFunction f = nullptr;
        Check(xrGetInstanceProcAddr(instance_, name, &f), name);
        return reinterpret_cast<F>(f);
    }

    void UploadPixels(int id, int32_t w, int32_t h, const std::vector<uint8_t>& rgba) {
        auto it = layers_.find(id);
        if (it != layers_.end() && (it->second.width != w || it->second.height != h)) { DestroyLayer(id); it = layers_.end(); }
        if (it == layers_.end()) {
            Layer l;
            l.width = w; l.height = h;
            XrSwapchainCreateInfo ci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
            ci.usageFlags = XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT | XR_SWAPCHAIN_USAGE_TRANSFER_DST_BIT;
            ci.format = GL_SRGB8_ALPHA8;
            ci.sampleCount = ci.faceCount = ci.arraySize = ci.mipCount = 1;
            ci.width = static_cast<uint32_t>(w);
            ci.height = static_cast<uint32_t>(h);
            Check(xrCreateSwapchain(session_, &ci, &l.swapchain), "Creating a panel");
            uint32_t n = 0;
            Check(xrEnumerateSwapchainImages(l.swapchain, 0, &n, nullptr), "Reading panel images");
            std::vector<XrSwapchainImageOpenGLESKHR> images(n, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
            Check(xrEnumerateSwapchainImages(l.swapchain, n, &n, reinterpret_cast<XrSwapchainImageBaseHeader*>(images.data())), "Reading panel images");
            for (auto& i : images) l.textures.push_back(i.image);
            it = layers_.emplace(id, l).first;
        }
        Layer& l = it->second;
        uint32_t index = 0;
        Check(xrAcquireSwapchainImage(l.swapchain, nullptr, &index), "Updating a panel");
        // From here the image is ours; the guard gives it back however this function ends.
        ImageRelease release{l.swapchain};
        XrSwapchainImageWaitInfo wait{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
        wait.timeout = XR_INFINITE_DURATION;
        Check(xrWaitSwapchainImage(l.swapchain, &wait), "Updating a panel");
        if (index >= l.textures.size()) throw std::runtime_error("the panel image index is out of range");
        glBindTexture(GL_TEXTURE_2D, l.textures[index]);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, rgba.data());
        glBindTexture(GL_TEXTURE_2D, 0);
        l.ready = true;
    }

    // Tells Kotlin a layer could not be made. The text is plain English because it may be shown.
    void SurfaceFailed(int id, const std::string& why) {
        jstring text = env_->NewStringUTF(why.c_str());
        Call("onSurfaceFailed", "(ILjava/lang/String;)V", static_cast<jint>(id), text);
        env_->DeleteLocalRef(text);
    }

    void CreateInstance() {
        PFN_xrInitializeLoaderKHR init = nullptr;
        Check(xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR", reinterpret_cast<PFN_xrVoidFunction*>(&init)), "Finding the OpenXR loader");
        XrLoaderInitInfoAndroidKHR loader{XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
        loader.applicationVM = g_vm;
        loader.applicationContext = activity_;
        Check(init(reinterpret_cast<XrLoaderInitInfoBaseHeaderKHR*>(&loader)), "Starting the OpenXR loader");

        uint32_t n = 0;
        Check(xrEnumerateInstanceExtensionProperties(nullptr, 0, &n, nullptr), "Listing extensions");
        std::vector<XrExtensionProperties> props(n, {XR_TYPE_EXTENSION_PROPERTIES});
        Check(xrEnumerateInstanceExtensionProperties(nullptr, n, &n, props.data()), "Listing extensions");
        auto has = [&](const char* e) {
            for (auto& p : props) if (!std::strcmp(p.extensionName, e)) return true;
            return false;
        };
        std::vector<const char*> ext;
        for (auto e : {XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME, XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME,
                       XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME, XR_FB_PASSTHROUGH_EXTENSION_NAME}) {
            if (!has(e)) throw std::runtime_error(std::string("This headset software lacks ") + e);
            ext.push_back(e);
        }
        // Optional extensions are enabled only when present; the app works without them.
        auto want = [&](const char* e) { if (!has(e)) return false; ext.push_back(e); return true; };
        filter_ = want(XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME);
        flip_ = want(XR_FB_COMPOSITION_LAYER_IMAGE_LAYOUT_EXTENSION_NAME);
        hands_ = has(XR_FB_HAND_TRACKING_AIM_EXTENSION_NAME) && want(XR_EXT_HAND_TRACKING_EXTENSION_NAME) && want(XR_FB_HAND_TRACKING_AIM_EXTENSION_NAME);
        colorSpace_ = want(XR_FB_COLOR_SPACE_EXTENSION_NAME);
        // Storage and query depend on the base extension, so all three are enabled together or not at all.
        spatial_ = has(XR_FB_SPATIAL_ENTITY_EXTENSION_NAME) && has(XR_FB_SPATIAL_ENTITY_STORAGE_EXTENSION_NAME) && has(XR_FB_SPATIAL_ENTITY_QUERY_EXTENSION_NAME);
        if (spatial_) {
            for (auto e : {XR_FB_SPATIAL_ENTITY_EXTENSION_NAME, XR_FB_SPATIAL_ENTITY_STORAGE_EXTENSION_NAME, XR_FB_SPATIAL_ENTITY_QUERY_EXTENSION_NAME}) ext.push_back(e);
        }

        XrInstanceCreateInfoAndroidKHR android{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
        android.applicationVM = g_vm;
        android.applicationActivity = activity_;
        XrInstanceCreateInfo ci{XR_TYPE_INSTANCE_CREATE_INFO, &android};
        std::strcpy(ci.applicationInfo.applicationName, "QuestMac");
        ci.applicationInfo.apiVersion = XR_API_VERSION_1_0;
        ci.enabledExtensionCount = static_cast<uint32_t>(ext.size());
        ci.enabledExtensionNames = ext.data();
        Check(xrCreateInstance(&ci, &instance_), "Creating the OpenXR instance");
        XrSystemGetInfo si{XR_TYPE_SYSTEM_GET_INFO};
        si.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
        Check(xrGetSystem(instance_, &si, &system_), "Finding the headset");

        XrSystemSpatialEntityPropertiesFB se{XR_TYPE_SYSTEM_SPATIAL_ENTITY_PROPERTIES_FB};
        // The property structs are chained only when their extensions are on.
        XrSystemHandTrackingPropertiesEXT hp{XR_TYPE_SYSTEM_HAND_TRACKING_PROPERTIES_EXT, spatial_ ? &se : nullptr};
        void* chained = hands_ ? static_cast<void*>(&hp) : (spatial_ ? static_cast<void*>(&se) : nullptr);
        XrSystemProperties sp{XR_TYPE_SYSTEM_PROPERTIES, chained};
        Check(xrGetSystemProperties(instance_, system_, &sp), "Reading headset properties");
        hands_ = hands_ && hp.supportsHandTracking;
        anchorsSupported_ = spatial_ && se.supportsSpatialEntity;
        Note("Headset: " + std::string(sp.systemName) + ", max layers " + std::to_string(sp.graphicsProperties.maxLayerCount) +
             ", max layer size " + std::to_string(sp.graphicsProperties.maxSwapchainImageWidth) + "x" + std::to_string(sp.graphicsProperties.maxSwapchainImageHeight) +
             ", video flip " + (flip_ ? "yes" : "no") + ", text filtering " + (filter_ ? "yes" : "no") + ", hand tracking " + (hands_ ? "yes" : "no") +
             ", spatial anchors " + (anchorsSupported_ ? "yes" : "no"));
    }

    void CreateEgl() {
        auto require = Proc<PFN_xrGetOpenGLESGraphicsRequirementsKHR>("xrGetOpenGLESGraphicsRequirementsKHR");
        XrGraphicsRequirementsOpenGLESKHR req{XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
        Check(require(instance_, system_, &req), "Reading graphics requirements");
        display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        eglInitialize(display_, nullptr, nullptr);
        const EGLint attrs[] = {EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT, EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                                EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE};
        EGLint count = 0;
        if (!eglChooseConfig(display_, attrs, &config_, 1, &count) || count < 1) throw std::runtime_error("No usable graphics config");
        const EGLint ctx[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        context_ = eglCreateContext(display_, config_, EGL_NO_CONTEXT, ctx);
        const EGLint pb[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
        surface_ = eglCreatePbufferSurface(display_, config_, pb);
        if (!eglMakeCurrent(display_, surface_, surface_, context_)) throw std::runtime_error("Could not start graphics");
    }

    void CreateSession() {
        XrGraphicsBindingOpenGLESAndroidKHR gfx{XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
        gfx.display = display_;
        gfx.config = config_;
        gfx.context = context_;
        XrSessionCreateInfo ci{XR_TYPE_SESSION_CREATE_INFO, &gfx};
        ci.systemId = system_;
        Check(xrCreateSession(instance_, &ci, &session_), "Starting the headset session");
        XrReferenceSpaceCreateInfo rs{XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
        rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
        rs.poseInReferenceSpace.orientation.w = 1;
        Check(xrCreateReferenceSpace(session_, &rs, &space_), "Creating the room space");
        rs.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
        Check(xrCreateReferenceSpace(session_, &rs, &view_), "Creating the head space");
        if (colorSpace_) {
            // Only colors suffer if this fails, so it is a note, not an error.
            auto setColorSpace = TryProc<PFN_xrSetColorSpaceFB>(instance_, "xrSetColorSpaceFB");
            if (!setColorSpace || XR_FAILED(setColorSpace(session_, XR_COLOR_SPACE_REC709_FB)))
                Note("Could not set the Rec. 709 color space; colors may look a little off");
        }
        anchors_.Setup(instance_, session_, space_, anchorsSupported_,
                       [this](int request, const std::string* uuid) { AnswerHost(env_, host_, request, uuid); },
                       [this](const std::string& text) { Note(text); });
    }

    void CreatePassthrough() {
        XrPassthroughCreateInfoFB pi{XR_TYPE_PASSTHROUGH_CREATE_INFO_FB};
        pi.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
        Check(Proc<PFN_xrCreatePassthroughFB>("xrCreatePassthroughFB")(session_, &pi, &passthrough_), "Starting passthrough");
        XrPassthroughLayerCreateInfoFB li{XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB};
        li.passthrough = passthrough_;
        li.flags = XR_PASSTHROUGH_IS_RUNNING_AT_CREATION_BIT_FB;
        li.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB;
        Check(Proc<PFN_xrCreatePassthroughLayerFB>("xrCreatePassthroughLayerFB")(session_, &li, &passthroughLayer_), "Creating the passthrough layer");
    }

    XrPath Path(const char* s) { XrPath p; Check(xrStringToPath(instance_, s, &p), s); return p; }

    XrAction Action(XrActionType type, const char* name) {
        XrActionCreateInfo ci{XR_TYPE_ACTION_CREATE_INFO};
        ci.actionType = type;
        std::strcpy(ci.actionName, name);
        std::strcpy(ci.localizedActionName, name);
        ci.countSubactionPaths = 2;
        ci.subactionPaths = side_;
        XrAction a = XR_NULL_HANDLE;
        Check(xrCreateAction(actions_, &ci, &a), name);
        return a;
    }

    void CreateInput() {
        side_[0] = Path("/user/hand/left");
        side_[1] = Path("/user/hand/right");
        XrActionSetCreateInfo si{XR_TYPE_ACTION_SET_CREATE_INFO};
        std::strcpy(si.actionSetName, "main");
        std::strcpy(si.localizedActionSetName, "Main");
        Check(xrCreateActionSet(instance_, &si, &actions_), "Setting up controllers");
        aim_ = Action(XR_ACTION_TYPE_POSE_INPUT, "aim");
        trigger_ = Action(XR_ACTION_TYPE_FLOAT_INPUT, "trigger");
        grip_ = Action(XR_ACTION_TYPE_FLOAT_INPUT, "grip");
        stick_ = Action(XR_ACTION_TYPE_VECTOR2F_INPUT, "stick");
        menu_ = Action(XR_ACTION_TYPE_BOOLEAN_INPUT, "menu");
        std::vector<XrActionSuggestedBinding> b;
        for (const char* hand : {"/user/hand/left", "/user/hand/right"}) {
            const std::string h = hand;
            b.push_back({aim_, Path((h + "/input/aim/pose").c_str())});
            b.push_back({trigger_, Path((h + "/input/trigger/value").c_str())});
            b.push_back({grip_, Path((h + "/input/squeeze/value").c_str())});
            b.push_back({stick_, Path((h + "/input/thumbstick").c_str())});
        }
        b.push_back({menu_, Path("/user/hand/left/input/menu/click")});
        XrInteractionProfileSuggestedBinding sb{XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
        sb.interactionProfile = Path("/interaction_profiles/oculus/touch_controller");
        sb.suggestedBindings = b.data();
        sb.countSuggestedBindings = static_cast<uint32_t>(b.size());
        Check(xrSuggestInteractionProfileBindings(instance_, &sb), "Setting up controller buttons");
        XrSessionActionSetsAttachInfo ai{XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
        ai.countActionSets = 1;
        ai.actionSets = &actions_;
        Check(xrAttachSessionActionSets(session_, &ai), "Attaching controllers");
        for (int i = 0; i < 2; ++i) {
            XrActionSpaceCreateInfo ci{XR_TYPE_ACTION_SPACE_CREATE_INFO};
            ci.action = aim_;
            ci.subactionPath = side_[i];
            ci.poseInActionSpace.orientation.w = 1;
            Check(xrCreateActionSpace(session_, &ci, &aimSpace_[i]), "Tracking controllers");
        }
        if (!hands_) return;
        auto create = Proc<PFN_xrCreateHandTrackerEXT>("xrCreateHandTrackerEXT");
        locateHand_ = Proc<PFN_xrLocateHandJointsEXT>("xrLocateHandJointsEXT");
        for (int i = 0; i < 2; ++i) {
            XrHandTrackerCreateInfoEXT ci{XR_TYPE_HAND_TRACKER_CREATE_INFO_EXT};
            ci.hand = i == 0 ? XR_HAND_LEFT_EXT : XR_HAND_RIGHT_EXT;
            ci.handJointSet = XR_HAND_JOINT_SET_DEFAULT_EXT;
            // Without the permission this fails; controllers still work.
            if (XR_FAILED(create(session_, &ci, &tracker_[i]))) { Note("Hand tracking is off or not allowed"); hands_ = false; return; }
        }
    }

    static bool Valid(XrSpaceLocationFlags f) {
        constexpr XrSpaceLocationFlags need = XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT;
        return (f & need) == need;
    }

    // An anchor counts only while the headset tracks it, not merely remembers where it was.
    static bool Tracked(XrSpaceLocationFlags f) {
        constexpr XrSpaceLocationFlags need = XR_SPACE_LOCATION_POSITION_VALID_BIT | XR_SPACE_LOCATION_ORIENTATION_VALID_BIT |
                                              XR_SPACE_LOCATION_POSITION_TRACKED_BIT | XR_SPACE_LOCATION_ORIENTATION_TRACKED_BIT;
        return (f & need) == need;
    }

    static float* PutPose(float* o, const XrPosef& p) {
        const float v[] = {p.position.x, p.position.y, p.position.z, p.orientation.x, p.orientation.y, p.orientation.z, p.orientation.w};
        std::copy(v, v + 7, o);
        return o + 7;
    }

    // Layout: dt, head pose (7), head valid, then per hand: kind, ray pose (7),
    // select, scroll, secondary, stick x, stick y, menu. Then the anchor pose (7)
    // and its valid flag, at kAnchorAt.
    void ReadInput(XrTime time) {
        float f[kFrameFloats] = {};
        f[0] = lastTime_ ? std::min(0.1f, static_cast<float>(time - lastTime_) * 1e-9f) : 0.0f;
        lastTime_ = time;
        XrSpaceLocation loc{XR_TYPE_SPACE_LOCATION};
        if (XR_SUCCEEDED(xrLocateSpace(view_, space_, time, &loc)) && Valid(loc.locationFlags)) { PutPose(f + 1, loc.pose); f[8] = 1; }

        if (focused_) {
            XrActiveActionSet active{actions_, XR_NULL_PATH};
            XrActionsSyncInfo sync{XR_TYPE_ACTIONS_SYNC_INFO};
            sync.countActiveActionSets = 1;
            sync.activeActionSets = &active;
            const bool controllers = xrSyncActions(session_, &sync) == XR_SUCCESS;
            for (int i = 0; i < 2; ++i) {
                float* o = f + 9 + i * kHandFloats;
                if (!(controllers && ReadController(i, time, o))) ReadHand(i, time, o);
            }
        }
        if (const XrSpace anchor = anchors_.current(); anchor != XR_NULL_HANDLE) {
            XrSpaceLocation anchorLoc{XR_TYPE_SPACE_LOCATION};
            if (XR_SUCCEEDED(xrLocateSpace(anchor, space_, time, &anchorLoc)) && Tracked(anchorLoc.locationFlags)) {
                PutPose(f + kAnchorAt, anchorLoc.pose);
                f[kAnchorAt + 7] = 1;
            }
        }
        env_->SetFloatArrayRegion(frameArray_, 0, kFrameFloats, f);
        Call("onFrame", "([F)V", frameArray_);
    }

    bool ReadController(int i, XrTime time, float* o) {
        XrActionStateGetInfo gi{XR_TYPE_ACTION_STATE_GET_INFO};
        gi.subactionPath = side_[i];
        gi.action = aim_;
        XrActionStatePose pose{XR_TYPE_ACTION_STATE_POSE};
        if (XR_FAILED(xrGetActionStatePose(session_, &gi, &pose)) || !pose.isActive) return false;
        XrSpaceLocation loc{XR_TYPE_SPACE_LOCATION};
        if (XR_FAILED(xrLocateSpace(aimSpace_[i], space_, time, &loc)) || !Valid(loc.locationFlags)) return false;
        auto number = [&](XrAction a) {
            gi.action = a;
            XrActionStateFloat s{XR_TYPE_ACTION_STATE_FLOAT};
            return XR_SUCCEEDED(xrGetActionStateFloat(session_, &gi, &s)) && s.isActive ? s.currentState : 0.0f;
        };
        // Different press and release points stop flicker at the edge.
        auto pressed = [](float v, bool& was) { return was = v > (was ? 0.35f : 0.6f); };
        o[0] = 2;
        PutPose(o + 1, loc.pose);
        o[8] = pressed(number(trigger_), triggerDown_[i]);
        o[10] = pressed(number(grip_), gripDown_[i]);
        gi.action = stick_;
        XrActionStateVector2f v{XR_TYPE_ACTION_STATE_VECTOR2F};
        if (XR_SUCCEEDED(xrGetActionStateVector2f(session_, &gi, &v)) && v.isActive) { o[11] = v.currentState.x; o[12] = v.currentState.y; }
        gi.action = menu_;
        XrActionStateBoolean m{XR_TYPE_ACTION_STATE_BOOLEAN};
        o[13] = XR_SUCCEEDED(xrGetActionStateBoolean(session_, &gi, &m)) && m.isActive && m.currentState;
        return true;
    }

    void ReadHand(int i, XrTime time, float* o) {
        if (!hands_) return;
        XrHandTrackingAimStateFB aim{XR_TYPE_HAND_TRACKING_AIM_STATE_FB};
        XrHandJointLocationEXT joints[XR_HAND_JOINT_COUNT_EXT];
        XrHandJointLocationsEXT locations{XR_TYPE_HAND_JOINT_LOCATIONS_EXT, &aim};
        locations.jointCount = XR_HAND_JOINT_COUNT_EXT;
        locations.jointLocations = joints;
        XrHandJointsLocateInfoEXT li{XR_TYPE_HAND_JOINTS_LOCATE_INFO_EXT};
        li.baseSpace = space_;
        li.time = time;
        if (XR_FAILED(locateHand_(tracker_[i], &li, &locations)) || !locations.isActive) return;
        // The system gesture (palm toward you) belongs to the headset's own menu.
        const bool usable = (aim.status & XR_HAND_TRACKING_AIM_VALID_BIT_FB) && !(aim.status & XR_HAND_TRACKING_AIM_SYSTEM_GESTURE_BIT_FB);
        o[13] = (aim.status & XR_HAND_TRACKING_AIM_MENU_PRESSED_BIT_FB) != 0;
        if (!usable) return;
        o[0] = 1;
        PutPose(o + 1, aim.aimPose);
        o[8] = (aim.status & XR_HAND_TRACKING_AIM_INDEX_PINCHING_BIT_FB) != 0;
        o[9] = (aim.status & XR_HAND_TRACKING_AIM_MIDDLE_PINCHING_BIT_FB) != 0;
        o[10] = (aim.status & XR_HAND_TRACKING_AIM_RING_PINCHING_BIT_FB) != 0;
    }

    bool PollEvents() {
        XrEventDataBuffer ev{XR_TYPE_EVENT_DATA_BUFFER};
        while (xrPollEvent(instance_, &ev) == XR_SUCCESS) {
            if (ev.type == XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING) return false;
            if (ev.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED) {
                const auto state = reinterpret_cast<XrEventDataSessionStateChanged*>(&ev)->state;
                LOGI("session state %d", state);
                const bool focused = state == XR_SESSION_STATE_FOCUSED;
                if (focused != focused_) { focused_ = focused; Call("onFocus", "(Z)V", static_cast<jboolean>(focused)); }
                if (state == XR_SESSION_STATE_READY) {
                    XrSessionBeginInfo bi{XR_TYPE_SESSION_BEGIN_INFO};
                    bi.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
                    Check(xrBeginSession(session_, &bi), "Beginning the session");
                    running_ = true;
                } else if (state == XR_SESSION_STATE_STOPPING) {
                    running_ = false;
                    Check(xrEndSession(session_), "Ending the session");
                } else if (state == XR_SESSION_STATE_EXITING || state == XR_SESSION_STATE_LOSS_PENDING) {
                    return false;
                }
            }
            if (ev.type == XR_TYPE_EVENT_DATA_REFERENCE_SPACE_CHANGE_PENDING) {
                const auto* change = reinterpret_cast<const XrEventDataReferenceSpaceChangePending*>(&ev);
                // The headset recentered. Monitors follow the anchor, so nothing else needs to move.
                if (change->referenceSpaceType == XR_REFERENCE_SPACE_TYPE_LOCAL) Call("onRecenter", "()V");
            }
            anchors_.OnEvent(ev);
            ev = {XR_TYPE_EVENT_DATA_BUFFER};
        }
        return true;
    }

    void Frame() {
        XrFrameWaitInfo wi{XR_TYPE_FRAME_WAIT_INFO};
        XrFrameState fs{XR_TYPE_FRAME_STATE};
        Check(xrWaitFrame(session_, &wi, &fs), "Waiting for a frame");
        predicted_ = fs.predictedDisplayTime;
        XrFrameBeginInfo bi{XR_TYPE_FRAME_BEGIN_INFO};
        Check(xrBeginFrame(session_, &bi), "Beginning a frame");
        // Kotlin places the layers from this frame's input, so nothing lags a frame behind.
        ReadInput(fs.predictedDisplayTime);
        std::vector<std::pair<int, Placement>> placed;
        {
            std::lock_guard<std::mutex> l(g_lock);
            for (auto& [id, p] : g_placements) if (p.visible) placed.emplace_back(id, p);
        }
        std::stable_sort(placed.begin(), placed.end(), [](auto& a, auto& b) { return a.second.order < b.second.order; });

        XrCompositionLayerPassthroughFB pt{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
        pt.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
        pt.layerHandle = passthroughLayer_;
        XrCompositionLayerSettingsFB settings{XR_TYPE_COMPOSITION_LAYER_SETTINGS_FB};
        settings.layerFlags = XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SUPER_SAMPLING_BIT_FB;
        const void* next = filter_ ? &settings : nullptr;
        // A video decoder writes the top row first, the compositor expects the bottom one.
        XrCompositionLayerImageLayoutFB flipped{XR_TYPE_COMPOSITION_LAYER_IMAGE_LAYOUT_FB};
        flipped.next = const_cast<void*>(next);
        flipped.flags = XR_COMPOSITION_LAYER_IMAGE_LAYOUT_VERTICAL_FLIP_BIT_FB;

        std::vector<std::pair<int, Placement>> drawable;
        for (auto& p : placed) {
            auto it = layers_.find(p.first);
            if (it != layers_.end() && it->second.ready) drawable.push_back(p);
        }
        // Over the budget, the lowest orders go first: the farthest monitors, see Kotlin.
        if (drawable.size() > kMaxQuads) {
            drawable.erase(drawable.begin(), drawable.begin() + static_cast<std::ptrdiff_t>(drawable.size() - kMaxQuads));
            if (!limitNoted_) {
                limitNoted_ = true;
                Note("More monitors than the headset can show at once; the farthest are hidden");
            }
        }

        std::vector<XrCompositionLayerQuad> quads;
        quads.reserve(drawable.size());  // pointers into it must stay valid
        std::vector<const XrCompositionLayerBaseHeader*> submit;
        if (fs.shouldRender) {
            submit.push_back(reinterpret_cast<XrCompositionLayerBaseHeader*>(&pt));
            for (auto& [id, p] : drawable) {
                auto it = layers_.find(id);
                const bool video = it->second.textures.empty();
                XrCompositionLayerQuad q{XR_TYPE_COMPOSITION_LAYER_QUAD, video && flip_ ? &flipped : next};
                if (!it->second.textures.empty()) q.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
                q.space = space_;
                q.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
                q.subImage.swapchain = it->second.swapchain;
                q.subImage.imageRect.extent = {it->second.width, it->second.height};
                q.pose = p.pose;
                q.size = {p.width, p.height};
                quads.push_back(q);
                submit.push_back(reinterpret_cast<XrCompositionLayerBaseHeader*>(&quads.back()));
            }
        }
        XrFrameEndInfo ei{XR_TYPE_FRAME_END_INFO};
        ei.displayTime = fs.predictedDisplayTime;
        ei.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
        ei.layerCount = static_cast<uint32_t>(submit.size());
        ei.layers = submit.data();
        Check(xrEndFrame(session_, &ei), "Showing a frame");
    }

    void Destroy() {
        // Decoders write into our surfaces, so they must stop before the swapchains go.
        Call("onSurfacesLost", "()V");
        // Commands queued from now on are answered at once by the caller, so nothing is left waiting.
        std::multiset<int> unstarted;
        {
            std::lock_guard<std::mutex> l(g_lock);
            g_running = false;
            unstarted.swap(g_unstarted);
            g_commands.clear();
            g_placements.clear();
        }
        anchors_.Shutdown();
        for (int request : unstarted) AnswerHost(env_, host_, request, nullptr);
        for (auto& [id, l] : layers_) xrDestroySwapchain(l.swapchain);
        if (frameArray_) env_->DeleteGlobalRef(frameArray_);
        // Destroying the instance frees the session, space and passthrough objects too.
        if (instance_) xrDestroyInstance(instance_);
        if (display_ != EGL_NO_DISPLAY) {
            eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (surface_ != EGL_NO_SURFACE) eglDestroySurface(display_, surface_);
            if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, context_);
        }
    }

    void Note(const std::string& s) {
        jstring j = env_->NewStringUTF(s.c_str());
        Call("onNote", "(Ljava/lang/String;)V", j);
        env_->DeleteLocalRef(j);
    }

    template <typename... A> void Call(const char* name, const char* sig, A... args) {
        CallHost(env_, host_, name, sig, args...);
    }

    JNIEnv* env_;
    jobject host_, activity_;
    std::map<int, Layer> layers_;
    jfloatArray frameArray_ = nullptr;
    XrInstance instance_ = XR_NULL_HANDLE;
    XrSystemId system_ = XR_NULL_SYSTEM_ID;
    XrSession session_ = XR_NULL_HANDLE;
    XrSpace space_ = XR_NULL_HANDLE, view_ = XR_NULL_HANDLE;
    XrActionSet actions_ = XR_NULL_HANDLE;
    XrAction aim_ = XR_NULL_HANDLE, trigger_ = XR_NULL_HANDLE, grip_ = XR_NULL_HANDLE, stick_ = XR_NULL_HANDLE, menu_ = XR_NULL_HANDLE;
    XrPath side_[2] = {};
    XrSpace aimSpace_[2] = {};
    XrHandTrackerEXT tracker_[2] = {};
    PFN_xrLocateHandJointsEXT locateHand_ = nullptr;
    bool triggerDown_[2] = {}, gripDown_[2] = {};
    XrTime lastTime_ = 0;
    XrTime predicted_ = 0;  // the newest predicted display time, for anchor creation
    XrPassthroughFB passthrough_ = XR_NULL_HANDLE;
    XrPassthroughLayerFB passthroughLayer_ = XR_NULL_HANDLE;
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface surface_ = EGL_NO_SURFACE;
    Anchors anchors_;
    bool filter_ = false, flip_ = false, hands_ = false, colorSpace_ = false, spatial_ = false, anchorsSupported_ = false;
    bool focused_ = false, running_ = false, exitRequested_ = false, limitNoted_ = false;
};

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

#define HOST(ret, name) extern "C" JNIEXPORT ret JNICALL Java_dev_questmac_XrHost_##name

HOST(void, nativeStart)(JNIEnv* env, jobject self, jobject act) {
    g_quit = false;
    { std::lock_guard<std::mutex> l(g_lock); g_running = true; }
    jobject host = env->NewGlobalRef(self), activity = env->NewGlobalRef(act);
    g_thread = std::thread([host, activity] {
        JNIEnv* e = nullptr;
        g_vm->AttachCurrentThread(&e, nullptr);
        std::string error;
        try {
            XrApp app(e, host, activity);
            app.Run();
        } catch (const std::exception& x) {
            error = x.what();
        }
        jclass c = e->GetObjectClass(host);
        jstring message = error.empty() ? nullptr : e->NewStringUTF(error.c_str());
        e->CallVoidMethod(host, e->GetMethodID(c, "onEnded", "(Ljava/lang/String;)V"), message);
        if (e->ExceptionCheck()) { e->ExceptionDescribe(); e->ExceptionClear(); }
        e->DeleteGlobalRef(host);
        e->DeleteGlobalRef(activity);
        g_vm->DetachCurrentThread();
    });
}

HOST(void, nativeStop)(JNIEnv*, jobject) {
    g_quit = true;
    if (g_thread.joinable()) g_thread.join();
}

HOST(void, nativeCreateSurface)(JNIEnv*, jobject, jint id, jint w, jint h) {
    Post([=](XrApp& a) { a.CreateSurfaceLayer(id, w, h); });
}

HOST(void, nativeDestroy)(JNIEnv*, jobject, jint id) {
    { std::lock_guard<std::mutex> l(g_lock); g_placements.erase(id); }
    Post([=](XrApp& a) { a.DestroyLayer(id); });
}

HOST(void, nativeUpload)(JNIEnv* env, jobject, jint id, jint w, jint h, jobject buffer) {
    const auto* p = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    const size_t row = static_cast<size_t>(w) * 4, rows = static_cast<size_t>(h);
    if (!p || env->GetDirectBufferCapacity(buffer) < static_cast<jlong>(row * rows)) return;
    std::call_once(g_texelOnce, BuildTexels);
    // OpenGL's first row is the bottom one; a bitmap's is the top one. Alpha is kept, color is converted.
    std::vector<uint8_t> px(row * rows);
    for (size_t y = 0; y < rows; ++y) {
        const uint8_t* src = p + (rows - 1 - y) * row;
        uint8_t* dst = &px[y * row];
        for (size_t x = 0; x < row; x += 4) {
            const uint8_t a = src[x + 3];
            dst[x] = g_texel[a][src[x]];
            dst[x + 1] = g_texel[a][src[x + 1]];
            dst[x + 2] = g_texel[a][src[x + 2]];
            dst[x + 3] = a;
        }
    }
    Post([id, w, h, px = std::move(px)](XrApp& a) { a.Upload(id, w, h, px); });
}

HOST(void, nativePlace)(JNIEnv*, jobject, jint id, jboolean visible, jint order, jfloat x, jfloat y, jfloat z,
                        jfloat qx, jfloat qy, jfloat qz, jfloat qw, jfloat width, jfloat height) {
    std::lock_guard<std::mutex> l(g_lock);
    g_placements[id] = {visible == JNI_TRUE, {{qx, qy, qz, qw}, {x, y, z}}, width, height, order};
}

// The answers for anchor requests that could not be queued come straight back to Kotlin on this thread.
HOST(void, nativeCreateAnchor)(JNIEnv* env, jobject self, jint request, jfloat x, jfloat y, jfloat z,
                               jfloat qx, jfloat qy, jfloat qz, jfloat qw) {
    const XrPosef pose{{qx, qy, qz, qw}, {x, y, z}};
    if (!Post([=](XrApp& a) { Started(request); a.CreateAnchor(request, pose); }, request)) AnswerHost(env, self, request, nullptr);
}

HOST(void, nativeFindAnchor)(JNIEnv* env, jobject self, jint request, jstring uuid) {
    const std::string text = JavaString(env, uuid);
    if (!Post([=](XrApp& a) { Started(request); a.FindAnchor(request, text); }, request)) AnswerHost(env, self, request, nullptr);
}

HOST(void, nativeEraseAnchor)(JNIEnv* env, jobject, jstring uuid) {
    const std::string text = JavaString(env, uuid);
    Post([=](XrApp& a) { a.EraseAnchor(text); });
}
