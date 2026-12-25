// OpenXR session with passthrough and one compositor layer per monitor.
// Every layer is an Android Surface: MediaCodec writes to it directly, so video
// skips our renderer and is sampled once, by the compositor. That keeps text sharp.
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <android/log.h>
#include <jni.h>

#include <atomic>
#include <cmath>
#include <cstring>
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

JavaVM* g_vm = nullptr;
std::thread g_thread;
std::atomic<bool> g_quit{false}, g_focused{false};
std::atomic<uint32_t> g_visible{0};

struct LayerSpec {
    int32_t width, height;
    float meters, x, y, z, yaw, pitch;
    bool curved;
};

struct Layer {
    LayerSpec spec;
    XrSwapchain swapchain = XR_NULL_HANDLE;
};

// Yaw about Y, then pitch about the panel's own X axis.
XrQuaternionf Rotation(float yaw, float pitch) {
    const float cy = std::cos(yaw / 2), sy = std::sin(yaw / 2), cp = std::cos(pitch / 2), sp = std::sin(pitch / 2);
    return {cy * sp, sy * cp, -sy * sp, cy * cp};
}

class XrApp {
public:
    XrApp(JNIEnv* env, jobject activity, std::vector<LayerSpec> specs) : env_(env), activity_(activity) {
        for (const auto& s : specs) layers_.push_back({s});
    }
    ~XrApp() { Destroy(); }

    void Run() {
        CreateInstance();
        CreateEgl();
        CreateSession();
        CreatePassthrough();
        CreateLayers();
        while (!g_quit || running_) {
            if (g_quit && running_ && !exitRequested_) { xrRequestExitSession(session_); exitRequested_ = true; }
            if (!PollEvents()) break;
            if (running_) Frame();
            else if (g_quit) break;
            else std::this_thread::sleep_for(std::chrono::milliseconds(20));
        }
    }

private:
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
        if ((cylinder_ = has(XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME))) ext.push_back(XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME);
        if ((filter_ = has(XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME))) ext.push_back(XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME);

        XrInstanceCreateInfoAndroidKHR android{XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
        android.applicationVM = g_vm;
        android.applicationActivity = activity_;
        XrInstanceCreateInfo ci{XR_TYPE_INSTANCE_CREATE_INFO, &android};
        std::strcpy(ci.applicationInfo.applicationName, "QuestMac Probe");
        ci.applicationInfo.apiVersion = XR_API_VERSION_1_0;
        ci.enabledExtensionCount = static_cast<uint32_t>(ext.size());
        ci.enabledExtensionNames = ext.data();
        Check(xrCreateInstance(&ci, &instance_), "Creating the OpenXR instance");
        XrSystemGetInfo si{XR_TYPE_SYSTEM_GET_INFO};
        si.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
        Check(xrGetSystem(instance_, &si, &system_), "Finding the headset");

        XrSystemProperties sp{XR_TYPE_SYSTEM_PROPERTIES};
        Check(xrGetSystemProperties(instance_, system_, &sp), "Reading headset properties");
        Note("Headset: " + std::string(sp.systemName) + ", max layers " + std::to_string(sp.graphicsProperties.maxLayerCount) +
             ", max layer size " + std::to_string(sp.graphicsProperties.maxSwapchainImageWidth) + "x" + std::to_string(sp.graphicsProperties.maxSwapchainImageHeight) +
             ", curved layers " + (cylinder_ ? "yes" : "no") + ", text filtering " + (filter_ ? "yes" : "no"));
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

    void CreateLayers() {
        auto create = Proc<PFN_xrCreateSwapchainAndroidSurfaceKHR>("xrCreateSwapchainAndroidSurfaceKHR");
        jclass surfaceClass = env_->FindClass("android/view/Surface");
        jobjectArray surfaces = env_->NewObjectArray(static_cast<jsize>(layers_.size()), surfaceClass, nullptr);
        for (size_t i = 0; i < layers_.size(); ++i) {
            // For Surface swapchains the spec wants format and all counts left at zero.
            XrSwapchainCreateInfo ci{XR_TYPE_SWAPCHAIN_CREATE_INFO};
            ci.usageFlags = XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT;
            ci.width = static_cast<uint32_t>(layers_[i].spec.width);
            ci.height = static_cast<uint32_t>(layers_[i].spec.height);
            jobject surface = nullptr;
            Check(create(session_, &ci, &layers_[i].swapchain, &surface), "Creating a monitor surface");
            env_->SetObjectArrayElement(surfaces, static_cast<jsize>(i), surface);
        }
        Call("onSurfaces", "([Landroid/view/Surface;)V", surfaces);
        handedOut_ = true;
        env_->DeleteLocalRef(surfaces);
        env_->DeleteLocalRef(surfaceClass);
    }

    bool PollEvents() {
        XrEventDataBuffer ev{XR_TYPE_EVENT_DATA_BUFFER};
        while (xrPollEvent(instance_, &ev) == XR_SUCCESS) {
            if (ev.type == XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING) return false;
            if (ev.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED) {
                const auto state = reinterpret_cast<XrEventDataSessionStateChanged*>(&ev)->state;
                LOGI("session state %d", state);
                g_focused = state == XR_SESSION_STATE_FOCUSED;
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
            ev = {XR_TYPE_EVENT_DATA_BUFFER};
        }
        return true;
    }

    void Frame() {
        XrFrameWaitInfo wi{XR_TYPE_FRAME_WAIT_INFO};
        XrFrameState fs{XR_TYPE_FRAME_STATE};
        Check(xrWaitFrame(session_, &wi, &fs), "Waiting for a frame");
        XrFrameBeginInfo bi{XR_TYPE_FRAME_BEGIN_INFO};
        Check(xrBeginFrame(session_, &bi), "Beginning a frame");

        XrCompositionLayerPassthroughFB pt{XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
        pt.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
        pt.layerHandle = passthroughLayer_;
        XrCompositionLayerSettingsFB settings{XR_TYPE_COMPOSITION_LAYER_SETTINGS_FB};
        settings.layerFlags = XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SUPER_SAMPLING_BIT_FB;
        const void* next = filter_ ? &settings : nullptr;

        std::vector<XrCompositionLayerQuad> quads(layers_.size(), {XR_TYPE_COMPOSITION_LAYER_QUAD});
        std::vector<XrCompositionLayerCylinderKHR> cylinders(layers_.size(), {XR_TYPE_COMPOSITION_LAYER_CYLINDER_KHR});
        std::vector<const XrCompositionLayerBaseHeader*> submit;
        if (fs.shouldRender) {
            submit.push_back(reinterpret_cast<XrCompositionLayerBaseHeader*>(&pt));
            for (size_t i = 0; i < layers_.size(); ++i) {
                if (!(g_visible & (1u << i))) continue;
                const LayerSpec& s = layers_[i].spec;
                XrSwapchainSubImage image{};
                image.swapchain = layers_[i].swapchain;
                image.imageRect.extent = {s.width, s.height};
                XrPosef pose{Rotation(s.yaw, s.pitch), {s.x, s.y, s.z}};
                const float aspect = static_cast<float>(s.width) / static_cast<float>(s.height);
                if (s.curved && cylinder_) {
                    constexpr float kRadius = 1.2f;  // pose is the cylinder's axis, so step back by the radius
                    auto& c = cylinders[i];
                    c.next = next; c.space = space_; c.eyeVisibility = XR_EYE_VISIBILITY_BOTH; c.subImage = image;
                    c.pose = pose;
                    c.pose.position.x += kRadius * std::sin(s.yaw) * std::cos(s.pitch);
                    c.pose.position.y -= kRadius * std::sin(s.pitch);
                    c.pose.position.z += kRadius * std::cos(s.yaw) * std::cos(s.pitch);
                    c.radius = kRadius; c.centralAngle = s.meters / kRadius; c.aspectRatio = aspect;
                    submit.push_back(reinterpret_cast<XrCompositionLayerBaseHeader*>(&c));
                } else {
                    auto& q = quads[i];
                    q.next = next; q.space = space_; q.eyeVisibility = XR_EYE_VISIBILITY_BOTH; q.subImage = image;
                    q.pose = pose; q.size = {s.meters, s.meters / aspect};
                    submit.push_back(reinterpret_cast<XrCompositionLayerBaseHeader*>(&q));
                }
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
        g_focused = false;
        // Decoders write into our surfaces, so they must stop before the swapchains go.
        if (handedOut_) Call("onSurfacesLost", "()V");
        for (auto& l : layers_) if (l.swapchain) xrDestroySwapchain(l.swapchain);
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
        jclass c = env_->GetObjectClass(activity_);
        env_->CallVoidMethod(activity_, env_->GetMethodID(c, name, sig), args...);
        if (env_->ExceptionCheck()) { env_->ExceptionDescribe(); env_->ExceptionClear(); }
        env_->DeleteLocalRef(c);
    }

    JNIEnv* env_;
    jobject activity_;
    std::vector<Layer> layers_;
    XrInstance instance_ = XR_NULL_HANDLE;
    XrSystemId system_ = XR_NULL_SYSTEM_ID;
    XrSession session_ = XR_NULL_HANDLE;
    XrSpace space_ = XR_NULL_HANDLE;
    XrPassthroughFB passthrough_ = XR_NULL_HANDLE;
    XrPassthroughLayerFB passthroughLayer_ = XR_NULL_HANDLE;
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface surface_ = EGL_NO_SURFACE;
    bool cylinder_ = false, filter_ = false, running_ = false, exitRequested_ = false, handedOut_ = false;
};

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

// Each layer is 9 floats: width px, height px, width m, x, y, z, yaw, pitch, curved.
extern "C" JNIEXPORT void JNICALL Java_dev_questmac_probe_MainActivity_nativeStart(JNIEnv* env, jobject self, jfloatArray packed) {
    std::vector<float> f(static_cast<size_t>(env->GetArrayLength(packed)));
    env->GetFloatArrayRegion(packed, 0, static_cast<jsize>(f.size()), f.data());
    std::vector<LayerSpec> specs;
    for (size_t i = 0; i + 9 <= f.size(); i += 9)
        specs.push_back({static_cast<int32_t>(f[i]), static_cast<int32_t>(f[i + 1]), f[i + 2], f[i + 3], f[i + 4], f[i + 5], f[i + 6], f[i + 7], f[i + 8] != 0});
    g_quit = false;
    jobject activity = env->NewGlobalRef(self);
    g_thread = std::thread([activity, specs] {
        JNIEnv* e = nullptr;
        g_vm->AttachCurrentThread(&e, nullptr);
        std::string error;
        try {
            XrApp app(e, activity, specs);
            app.Run();
        } catch (const std::exception& x) {
            error = x.what();
        }
        jclass c = e->GetObjectClass(activity);
        jstring message = error.empty() ? nullptr : e->NewStringUTF(error.c_str());
        e->CallVoidMethod(activity, e->GetMethodID(c, "onXrEnded", "(Ljava/lang/String;)V"), message);
        if (e->ExceptionCheck()) { e->ExceptionDescribe(); e->ExceptionClear(); }
        e->DeleteGlobalRef(activity);
        g_vm->DetachCurrentThread();
    });
}

extern "C" JNIEXPORT void JNICALL Java_dev_questmac_probe_MainActivity_nativeStop(JNIEnv*, jobject) {
    g_quit = true;
    if (g_thread.joinable()) g_thread.join();
}

extern "C" JNIEXPORT void JNICALL Java_dev_questmac_probe_MainActivity_nativeSetVisible(JNIEnv*, jobject, jint mask) {
    g_visible = static_cast<uint32_t>(mask);
}

extern "C" JNIEXPORT jboolean JNICALL Java_dev_questmac_probe_MainActivity_nativeIsFocused(JNIEnv*, jobject) {
    return g_focused ? JNI_TRUE : JNI_FALSE;
}
