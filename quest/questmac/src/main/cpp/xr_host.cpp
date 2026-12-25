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
#include <cmath>
#include <cstring>
#include <functional>
#include <map>
#include <mutex>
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

// Shared with Kotlin threads.
std::mutex g_lock;
std::map<int, Placement> g_placements;
std::vector<std::function<void(class XrApp&)>> g_commands;

void Post(std::function<void(XrApp&)> f) {
    std::lock_guard<std::mutex> l(g_lock);
    g_commands.push_back(std::move(f));
}

constexpr int kHandFloats = 14, kFrameFloats = 9 + 2 * kHandFloats;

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
        Check(Proc<PFN_xrCreateSwapchainAndroidSurfaceKHR>("xrCreateSwapchainAndroidSurfaceKHR")(session_, &ci, &l.swapchain, &surface), "Creating a monitor surface");
        layers_[id] = l;
        Call("onSurface", "(ILandroid/view/Surface;)V", static_cast<jint>(id), surface);
    }

    void Upload(int id, int32_t w, int32_t h, const std::vector<uint8_t>& rgba) {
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
        XrSwapchainImageWaitInfo wait{XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
        wait.timeout = XR_INFINITE_DURATION;
        Check(xrWaitSwapchainImage(l.swapchain, &wait), "Updating a panel");
        glBindTexture(GL_TEXTURE_2D, l.textures[index]);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, rgba.data());
        glBindTexture(GL_TEXTURE_2D, 0);
        Check(xrReleaseSwapchainImage(l.swapchain, nullptr), "Updating a panel");
        l.ready = true;
    }

    void DestroyLayer(int id) {
        auto it = layers_.find(id);
        if (it == layers_.end()) return;
        xrDestroySwapchain(it->second.swapchain);
        layers_.erase(it);
    }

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
        auto want = [&](const char* e) { if (!has(e)) return false; ext.push_back(e); return true; };
        filter_ = want(XR_FB_COMPOSITION_LAYER_SETTINGS_EXTENSION_NAME);
        hands_ = has(XR_FB_HAND_TRACKING_AIM_EXTENSION_NAME) && want(XR_EXT_HAND_TRACKING_EXTENSION_NAME) && want(XR_FB_HAND_TRACKING_AIM_EXTENSION_NAME);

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

        XrSystemHandTrackingPropertiesEXT hp{XR_TYPE_SYSTEM_HAND_TRACKING_PROPERTIES_EXT};
        XrSystemProperties sp{XR_TYPE_SYSTEM_PROPERTIES, hands_ ? &hp : nullptr};
        Check(xrGetSystemProperties(instance_, system_, &sp), "Reading headset properties");
        hands_ = hands_ && hp.supportsHandTracking;
        Note("Headset: " + std::string(sp.systemName) + ", max layers " + std::to_string(sp.graphicsProperties.maxLayerCount) +
             ", max layer size " + std::to_string(sp.graphicsProperties.maxSwapchainImageWidth) + "x" + std::to_string(sp.graphicsProperties.maxSwapchainImageHeight) +
             ", text filtering " + (filter_ ? "yes" : "no") + ", hand tracking " + (hands_ ? "yes" : "no"));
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

    static float* PutPose(float* o, const XrPosef& p) {
        const float v[] = {p.position.x, p.position.y, p.position.z, p.orientation.x, p.orientation.y, p.orientation.z, p.orientation.w};
        std::copy(v, v + 7, o);
        return o + 7;
    }

    // Layout: dt, head pose (7), head valid, then per hand: kind, ray pose (7),
    // select, scroll, secondary, stick x, stick y, menu.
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

        std::vector<XrCompositionLayerQuad> quads;
        quads.reserve(placed.size());  // pointers into it must stay valid
        std::vector<const XrCompositionLayerBaseHeader*> submit;
        if (fs.shouldRender) {
            submit.push_back(reinterpret_cast<XrCompositionLayerBaseHeader*>(&pt));
            for (auto& [id, p] : placed) {
                auto it = layers_.find(id);
                if (it == layers_.end() || !it->second.ready) continue;
                XrCompositionLayerQuad q{XR_TYPE_COMPOSITION_LAYER_QUAD, next};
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
        for (auto& [id, l] : layers_) xrDestroySwapchain(l.swapchain);
        { std::lock_guard<std::mutex> l(g_lock); g_commands.clear(); g_placements.clear(); }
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
        jclass c = env_->GetObjectClass(host_);
        env_->CallVoidMethod(host_, env_->GetMethodID(c, name, sig), args...);
        if (env_->ExceptionCheck()) { env_->ExceptionDescribe(); env_->ExceptionClear(); }
        env_->DeleteLocalRef(c);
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
    XrPassthroughFB passthrough_ = XR_NULL_HANDLE;
    XrPassthroughLayerFB passthroughLayer_ = XR_NULL_HANDLE;
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLConfig config_ = nullptr;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface surface_ = EGL_NO_SURFACE;
    bool filter_ = false, hands_ = false, focused_ = false, running_ = false, exitRequested_ = false;
};

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

#define HOST(ret, name) extern "C" JNIEXPORT ret JNICALL Java_dev_questmac_XrHost_##name

HOST(void, nativeStart)(JNIEnv* env, jobject self, jobject act) {
    g_quit = false;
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

HOST(void, nativeUpload)(JNIEnv* env, jobject, jint id, jint w, jint h, jobject buffer) {
    const auto* p = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    const size_t row = static_cast<size_t>(w) * 4, rows = static_cast<size_t>(h);
    if (!p || env->GetDirectBufferCapacity(buffer) < static_cast<jlong>(row * rows)) return;
    // OpenGL's first row is the bottom one; a bitmap's is the top one.
    std::vector<uint8_t> px(row * rows);
    for (size_t y = 0; y < rows; ++y) std::memcpy(&px[y * row], p + (rows - 1 - y) * row, row);
    Post([id, w, h, px = std::move(px)](XrApp& a) { a.Upload(id, w, h, px); });
}

HOST(void, nativePlace)(JNIEnv*, jobject, jint id, jboolean visible, jint order, jfloat x, jfloat y, jfloat z,
                        jfloat qx, jfloat qy, jfloat qz, jfloat qw, jfloat width, jfloat height) {
    std::lock_guard<std::mutex> l(g_lock);
    g_placements[id] = {visible == JNI_TRUE, {{qx, qy, qz, qw}, {x, y, z}}, width, height, order};
}
