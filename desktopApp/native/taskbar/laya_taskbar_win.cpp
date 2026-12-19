// Taskbar thumbnail buttons: Previous / Play-Pause / Next under the window's preview.
//
// ITaskbarList3::ThumbBarAddButtons hangs up to seven buttons off a top-level window; a press
// comes back to that window as WM_COMMAND with THBN_CLICKED in the high word. So this library
// puts a window procedure in front of the app's frame (the same way laya_window's frame does,
// with SetWindowLongPtrW, which chains whichever of the two goes in first), adds the buttons on
// the window's own thread, and calls DesktopTaskbarButtons.onButton(int) for a press.
//
// Windows forgets the buttons whenever the taskbar button goes away — the window hidden to the
// tray, Explorer restarted — and says so with the registered "TaskbarButtonCreated" message once
// a new one exists; the buttons are added again then.
//
// The icons are drawn by Kotlin (antialiased, at the size asked for here) and handed in as ARGB.
// Plain Win32 and COM, nothing WinRT: MinGW and MSVC both build it.

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <shobjidl.h>

#include <jni.h>

#include <atomic>
#include <cstring>
#include <cwchar>
#include <string>

namespace {

constexpr UINT BUTTON_PREVIOUS = 0;
constexpr UINT BUTTON_PLAY_PAUSE = 1;
constexpr UINT BUTTON_NEXT = 2;
constexpr UINT BUTTON_COUNT = 3;

// Posted from Java so every COM call happens on the thread that owns the window.
constexpr UINT WM_LAYA_THUMB_ADD = WM_APP + 0x51;
constexpr UINT WM_LAYA_THUMB_UPDATE = WM_APP + 0x52;

JavaVM* g_vm = nullptr;
// Resolved once in nativeInstall, on an app thread. A press arrives on AWT's toolkit thread,
// whose only Java frame is a JDK class, so FindClass there searches the boot loader and never
// finds DesktopTaskbarButtons.
jclass g_buttons_class = nullptr;
jmethodID g_on_button = nullptr;
HWND g_window = nullptr;
WNDPROC g_original_proc = nullptr;
UINT g_taskbar_created = 0;
ITaskbarList3* g_taskbar = nullptr;
bool g_added = false;

HICON g_icon_previous = nullptr;
HICON g_icon_play = nullptr;
HICON g_icon_pause = nullptr;
HICON g_icon_next = nullptr;

std::wstring g_tip_previous;
std::wstring g_tip_play;
std::wstring g_tip_pause;
std::wstring g_tip_next;

// Written from Java's threads, read on the window's.
std::atomic<bool> g_playing{false};
std::atomic<bool> g_has_track{false};
std::atomic<bool> g_enabled{false};

/** A 32-bit icon from straight (not premultiplied) ARGB pixels, top row first. */
HICON icon_from_argb(const jint* pixels, int size) {
    BITMAPV5HEADER header = {};
    header.bV5Size = sizeof(header);
    header.bV5Width = size;
    header.bV5Height = -size;  // top-down, as the pixels come
    header.bV5Planes = 1;
    header.bV5BitCount = 32;
    header.bV5Compression = BI_BITFIELDS;
    header.bV5RedMask = 0x00FF0000;
    header.bV5GreenMask = 0x0000FF00;
    header.bV5BlueMask = 0x000000FF;
    header.bV5AlphaMask = 0xFF000000;

    HDC screen = GetDC(nullptr);
    void* bits = nullptr;
    HBITMAP color = CreateDIBSection(
        screen, reinterpret_cast<BITMAPINFO*>(&header), DIB_RGB_COLORS, &bits, nullptr, 0);
    ReleaseDC(nullptr, screen);
    if (color == nullptr || bits == nullptr) return nullptr;
    std::memcpy(bits, pixels, static_cast<size_t>(size) * size * 4);

    // With a 32-bit colour bitmap the mask is ignored, but CreateIconIndirect still wants one.
    HBITMAP mask = CreateBitmap(size, size, 1, 1, nullptr);
    ICONINFO info = {};
    info.fIcon = TRUE;
    info.hbmColor = color;
    info.hbmMask = mask;
    HICON icon = CreateIconIndirect(&info);
    DeleteObject(color);
    if (mask != nullptr) DeleteObject(mask);
    return icon;
}

void copy_tip(wchar_t (&target)[260], const std::wstring& text) {
    wcsncpy(target, text.c_str(), 259);
    target[259] = L'\0';
}

/** The three buttons as they should look now. */
void describe(THUMBBUTTON (&buttons)[BUTTON_COUNT]) {
    const bool playing = g_playing.load();
    const bool track = g_has_track.load();
    const THUMBBUTTONMASK mask = static_cast<THUMBBUTTONMASK>(THB_ICON | THB_TOOLTIP | THB_FLAGS);
    const THUMBBUTTONFLAGS flags = track ? THBF_ENABLED : THBF_DISABLED;

    buttons[0] = {};
    buttons[0].dwMask = mask;
    buttons[0].iId = BUTTON_PREVIOUS;
    buttons[0].hIcon = g_icon_previous;
    buttons[0].dwFlags = flags;
    copy_tip(buttons[0].szTip, g_tip_previous);

    buttons[1] = {};
    buttons[1].dwMask = mask;
    buttons[1].iId = BUTTON_PLAY_PAUSE;
    buttons[1].hIcon = playing ? g_icon_pause : g_icon_play;
    buttons[1].dwFlags = flags;
    copy_tip(buttons[1].szTip, playing ? g_tip_pause : g_tip_play);

    buttons[2] = {};
    buttons[2].dwMask = mask;
    buttons[2].iId = BUTTON_NEXT;
    buttons[2].hIcon = g_icon_next;
    buttons[2].dwFlags = flags;
    copy_tip(buttons[2].szTip, g_tip_next);
}

ITaskbarList3* taskbar() {
    if (g_taskbar != nullptr) return g_taskbar;
    // AWT's toolkit thread, which owns the window, has COM already; this is a no-op there
    // (S_FALSE) and is deliberately never balanced: the thread keeps COM for its whole life.
    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    ITaskbarList3* list = nullptr;
    if (FAILED(CoCreateInstance(CLSID_TaskbarList, nullptr, CLSCTX_INPROC_SERVER, IID_ITaskbarList3,
                                reinterpret_cast<void**>(&list))) ||
        list == nullptr) {
        return nullptr;
    }
    if (FAILED(list->HrInit())) {
        list->Release();
        return nullptr;
    }
    g_taskbar = list;
    return g_taskbar;
}

/** On the window's thread. Fails quietly before the taskbar button exists; TaskbarButtonCreated retries. */
void add_buttons() {
    if (!g_enabled.load() || g_window == nullptr) return;
    ITaskbarList3* list = taskbar();
    if (list == nullptr) return;
    THUMBBUTTON buttons[BUTTON_COUNT];
    describe(buttons);
    if (g_added) {
        list->ThumbBarUpdateButtons(g_window, BUTTON_COUNT, buttons);
        return;
    }
    if (SUCCEEDED(list->ThumbBarAddButtons(g_window, BUTTON_COUNT, buttons))) {
        g_added = true;
    } else if (SUCCEEDED(list->ThumbBarUpdateButtons(g_window, BUTTON_COUNT, buttons))) {
        // Already there from an earlier add this library did not see succeed.
        g_added = true;
    }
}

void update_buttons() {
    if (!g_enabled.load() || !g_added || g_window == nullptr) return;
    ITaskbarList3* list = taskbar();
    if (list == nullptr) return;
    THUMBBUTTON buttons[BUTTON_COUNT];
    describe(buttons);
    list->ThumbBarUpdateButtons(g_window, BUTTON_COUNT, buttons);
}

/** Hands a press to Kotlin. Runs on the window's thread, which the JVM already knows (AWT's toolkit thread). */
void notify_button(int button) {
    JavaVM* vm = g_vm;
    if (vm == nullptr) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&env), nullptr) != JNI_OK) return;
        attached = true;
    }
    if (g_buttons_class != nullptr && g_on_button != nullptr) {
        env->CallStaticVoidMethod(g_buttons_class, g_on_button, static_cast<jint>(button));
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) vm->DetachCurrentThread();
}

LRESULT CALLBACK thumb_proc(HWND window, UINT message, WPARAM wparam, LPARAM lparam) {
    if (message == g_taskbar_created && g_taskbar_created != 0) {
        // A new taskbar button: whatever was added to the old one went with it.
        g_added = false;
        add_buttons();
    } else if (message == WM_LAYA_THUMB_ADD) {
        add_buttons();
        return 0;
    } else if (message == WM_LAYA_THUMB_UPDATE) {
        update_buttons();
        return 0;
    } else if (message == WM_COMMAND && HIWORD(wparam) == THBN_CLICKED && g_enabled.load()) {
        const UINT id = LOWORD(wparam);
        if (id < BUTTON_COUNT) {
            notify_button(static_cast<int>(id));
            return 0;
        }
    }
    WNDPROC original = g_original_proc;
    return original != nullptr
        ? CallWindowProcW(original, window, message, wparam, lparam)
        : DefWindowProcW(window, message, wparam, lparam);
}

std::wstring to_wide(JNIEnv* env, jstring text) {
    if (text == nullptr) return std::wstring();
    const jchar* chars = env->GetStringChars(text, nullptr);
    const jsize length = env->GetStringLength(text);
    std::wstring result(reinterpret_cast<const wchar_t*>(chars), static_cast<size_t>(length));
    env->ReleaseStringChars(text, chars);
    return result;
}

HICON icon_from_array(JNIEnv* env, jintArray pixels, int size) {
    if (pixels == nullptr || env->GetArrayLength(pixels) < size * size) return nullptr;
    jint* data = env->GetIntArrayElements(pixels, nullptr);
    if (data == nullptr) return nullptr;
    HICON icon = icon_from_argb(data, size);
    env->ReleaseIntArrayElements(pixels, data, JNI_ABORT);
    return icon;
}

void destroy_icon(HICON& icon) {
    if (icon != nullptr) DestroyIcon(icon);
    icon = nullptr;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

/** The icon edge, in pixels, the taskbar draws its thumbnail buttons at for this window's DPI. */
JNIEXPORT jint JNICALL
Java_com_music_laya_desktop_DesktopTaskbarButtons_nativeIconSize(JNIEnv*, jclass, jlong handle) {
    HWND window = reinterpret_cast<HWND>(handle);
    int size = 0;
    // GetSystemMetricsForDpi is Windows 10 1607 or later; looked up so older systems still load the DLL.
    using ForDpi = int(WINAPI*)(int, UINT);
    using DpiForWindow = UINT(WINAPI*)(HWND);
    HMODULE user32 = GetModuleHandleW(L"user32.dll");
    auto for_dpi = user32 != nullptr
        ? reinterpret_cast<ForDpi>(reinterpret_cast<void*>(GetProcAddress(user32, "GetSystemMetricsForDpi")))
        : nullptr;
    auto dpi_for_window = user32 != nullptr
        ? reinterpret_cast<DpiForWindow>(reinterpret_cast<void*>(GetProcAddress(user32, "GetDpiForWindow")))
        : nullptr;
    if (for_dpi != nullptr && dpi_for_window != nullptr && window != nullptr && IsWindow(window)) {
        size = for_dpi(SM_CXSMICON, dpi_for_window(window));
    }
    if (size <= 0) size = GetSystemMetrics(SM_CXSMICON);
    if (size <= 0) size = 16;
    return size;
}

/**
 * Puts the buttons on [handle]'s taskbar preview. The four icons are [size]×[size] straight ARGB.
 * False when the window is gone or its procedure could not be replaced.
 */
JNIEXPORT jboolean JNICALL
Java_com_music_laya_desktop_DesktopTaskbarButtons_nativeInstall(
    JNIEnv* env, jclass type, jlong handle, jint size,
    jintArray previous, jintArray play, jintArray pause, jintArray next,
    jstring tip_previous, jstring tip_play, jstring tip_pause, jstring tip_next) {
    HWND window = reinterpret_cast<HWND>(handle);
    if (window == nullptr || !IsWindow(window) || size <= 0 || size > 256) return JNI_FALSE;

    if (g_buttons_class == nullptr) {
        jmethodID method = env->GetStaticMethodID(type, "onButton", "(I)V");
        if (method == nullptr) {
            env->ExceptionClear();
            return JNI_FALSE;
        }
        g_on_button = method;
        g_buttons_class = static_cast<jclass>(env->NewGlobalRef(type));
    }

    g_tip_previous = to_wide(env, tip_previous);
    g_tip_play = to_wide(env, tip_play);
    g_tip_pause = to_wide(env, tip_pause);
    g_tip_next = to_wide(env, tip_next);

    // New icons first, then the old ones go: the window thread may be drawing with them.
    HICON icons[4] = {
        icon_from_array(env, previous, size),
        icon_from_array(env, play, size),
        icon_from_array(env, pause, size),
        icon_from_array(env, next, size),
    };
    if (icons[0] == nullptr || icons[1] == nullptr || icons[2] == nullptr || icons[3] == nullptr) {
        for (HICON icon : icons) if (icon != nullptr) DestroyIcon(icon);
        return JNI_FALSE;
    }
    HICON old[4] = {g_icon_previous, g_icon_play, g_icon_pause, g_icon_next};
    g_icon_previous = icons[0];
    g_icon_play = icons[1];
    g_icon_pause = icons[2];
    g_icon_next = icons[3];

    if (g_window != window || g_original_proc == nullptr) {
        if (g_taskbar_created == 0) g_taskbar_created = RegisterWindowMessageW(L"TaskbarButtonCreated");
        // An elevated Laya would otherwise never hear from Explorer, which runs unelevated.
        ChangeWindowMessageFilterEx(window, g_taskbar_created, MSGFLT_ALLOW, nullptr);
        ChangeWindowMessageFilterEx(window, WM_COMMAND, MSGFLT_ALLOW, nullptr);

        SetLastError(0);
        auto previous_proc = reinterpret_cast<WNDPROC>(
            SetWindowLongPtrW(window, GWLP_WNDPROC, reinterpret_cast<LONG_PTR>(thumb_proc)));
        if (previous_proc == nullptr && GetLastError() != 0) {
            for (HICON& icon : old) destroy_icon(icon);
            return JNI_FALSE;
        }
        g_original_proc = previous_proc;
        g_window = window;
        g_added = false;
    }
    g_enabled.store(true);
    // Added on the window's own thread. If the taskbar button does not exist yet, TaskbarButtonCreated adds them.
    PostMessageW(window, WM_LAYA_THUMB_ADD, 0, 0);
    // Taken off only once the window thread has moved to the new icons (it handles the post above
    // first); a few icons for the life of the process are not worth a race.
    (void)old;
    return JNI_TRUE;
}

/** The play/pause button follows [playing]; all three are greyed out without a track. */
JNIEXPORT void JNICALL
Java_com_music_laya_desktop_DesktopTaskbarButtons_nativeUpdate(
    JNIEnv*, jclass, jboolean playing, jboolean has_track) {
    const bool was_playing = g_playing.exchange(playing == JNI_TRUE);
    const bool had_track = g_has_track.exchange(has_track == JNI_TRUE);
    if (was_playing == (playing == JNI_TRUE) && had_track == (has_track == JNI_TRUE)) return;
    HWND window = g_window;
    if (window != nullptr && g_enabled.load()) PostMessageW(window, WM_LAYA_THUMB_UPDATE, 0, 0);
}

/**
 * Stops handling presses. The procedure stays in the chain (laya_window's may sit in front of it,
 * and taking ours out from under it would cut that one off); it only passes messages through.
 */
JNIEXPORT void JNICALL
Java_com_music_laya_desktop_DesktopTaskbarButtons_nativeStop(JNIEnv*, jclass) {
    g_enabled.store(false);
}

}  // extern "C"
