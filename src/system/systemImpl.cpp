//
//  systemImpl.cpp
//  Player
//
//  Created by ゾロアーク on 11/22/20.
//

#include "system.h"

#if defined(__WIN32__)
#include <stdlib.h>
#include <windows.h>
#elif defined(__ANDROID__)
#include <SDL_system.h>
#include <jni.h>
#else
#include <locale>
#endif

#include <SDL_loadso.h>
#include <cstring>
#include <string>

std::string systemImpl::getSystemLanguage() {
    static char buf[50] = {0};
#if defined(__WIN32__)
    wchar_t wbuf[50] = {0};
    LANGID lid = GetUserDefaultLangID();
    LCIDToLocaleName(lid, wbuf, sizeof(wbuf), 0);
    wcstombs(buf, wbuf, sizeof(buf));
#elif defined(__ANDROID__)
    /* The C locale of Android is always "C": ask Java, which answers like "fr_FR" */
    JNIEnv *env = (JNIEnv *)SDL_AndroidGetJNIEnv();
    if (env && env->PushLocalFrame(8) == 0) {
        jclass cls = env->FindClass("java/util/Locale");
        jmethodID getDefault = cls ? env->GetStaticMethodID(cls, "getDefault", "()Ljava/util/Locale;") : nullptr;
        jmethodID getLanguage = cls ? env->GetMethodID(cls, "getLanguage", "()Ljava/lang/String;") : nullptr;
        jmethodID getCountry = cls ? env->GetMethodID(cls, "getCountry", "()Ljava/lang/String;") : nullptr;
        jobject locale = (getDefault && getLanguage && getCountry) ? env->CallStaticObjectMethod(cls, getDefault) : nullptr;
        if (locale) {
            jstring parts[2] = {
                (jstring)env->CallObjectMethod(locale, getLanguage),
                (jstring)env->CallObjectMethod(locale, getCountry),
            };
            std::string name;
            for (jstring part : parts) {
                const char *chars = part ? env->GetStringUTFChars(part, nullptr) : nullptr;
                if (chars) {
                    if (chars[0]) {
                        if (!name.empty())
                            name += '_';
                        name += chars;
                    }
                    env->ReleaseStringUTFChars(part, chars);
                }
            }
            strncpy(buf, name.c_str(), sizeof(buf) - 1);
        }
        if (env->ExceptionCheck())
            env->ExceptionClear();
        env->PopLocalFrame(nullptr);
    }
#else
    strncpy(buf, std::locale("").name().c_str(), sizeof(buf));
#endif
    
    for (int i = 0; (size_t)i < strlen(buf); i++) {
#ifdef __WIN32__
        if (buf[i] == '-') {
            buf[i] = '_';
#else
        if (buf[i] == '.') {
            buf[i] = 0;
#endif
            break;
        }
    }
    return std::string(buf);
}

std::string systemImpl::getUserName() {
    
#ifdef __WIN32__
    // The Ruby binding gets the username from the environment loaded
    // with Ruby instead, should fix getting it from WinAPI at some point
    return std::string("unused");
#else
    /* Android has no user name: the answer is empty there */
    char ret[30]{};
    char *username = getenv("USER");
    if (username)
        strncpy(ret, username, sizeof(ret) - 1);
    return std::string(ret);
#endif
    
}
    
bool systemImpl::isWine() {
#if MKXPZ_PLATFORM != MKXPZ_PLATFORM_WINDOWS
    return false;
#else
    void *ntdll = SDL_LoadObject("ntdll.dll");
    return SDL_LoadFunction(ntdll, "wine_get_host_version") != 0;
#endif
}

bool systemImpl::isRosetta() {
    return false;
}

systemImpl::WineHostType systemImpl::getRealHostType() {
#if MKXPZ_PLATFORM == MKXPZ_PLATFORM_WINDOWS
    void *ntdll = SDL_LoadObject("ntdll.dll");
    void (*wine_get_host_version)(const char **, const char **) =
    (void (*)(const char **, const char **))SDL_LoadFunction(ntdll, "wine_get_host_version");
    
    if (wine_get_host_version == 0)
        return WineHostType::Windows;
    
    const char *kernel = 0;
    wine_get_host_version(&kernel, 0);

    if (!strcmp(kernel, "Darwin"))
        return WineHostType::Mac;
    if (!strcmp(kernel, "Linux"))
        return WineHostType::Linux;
    return WineHostType::Bsd;
#elif MKXPZ_PLATFORM == MKXPZ_PLATFORM_MACOS
    return WineHostType::Mac;
#elif MKXPZ_PLATFORM == MKXPZ_PLATFORM_LINUX
    return WineHostType::Linux;
#else
    return WineHostType::Bsd;
#endif
}

// HiDPI scaling not supported outside of macOS for now
int systemImpl::getScalingFactor() {
    return 1;
}
