// Native crash recorder (port of RootlessViPER4Android CrashGuard.cpp,
// report K11): sigaction on SIGSEGV/SIGBUS/SIGFPE/SIGILL/SIGABRT writes
// signal info, the fault context (pc/lr/sp/x0 on arm64) and the jamesdsp
// lines of /proc/self/maps next to the app's other diagnostics.
//
// It sits in front of whatever handler was installed before it (bionic's
// tombstone writer, and the crash reporter's native handler where there is
// one) and passes the signal on after recording, so those keep working.
// The app shows the file after restart.
//
// Chaining rework adapted from RootlessViPER4Android 9d101ee1: the previous
// action is saved, put back and then called (sa_sigaction or sa_handler as
// it was set up), with a SIG_DFL + raise fallback when there is nothing to
// call. The handler avoids snprintf, which is not safe in a signal context:
// the few numbers are built by hand, in the same text as before (0x-prefixed
// lowercase hex like %p).
#include <jni.h>
#include <signal.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <fcntl.h>
#include <ucontext.h>

static char gDir[512] = {0};
static const int kSignals[] = { SIGSEGV, SIGBUS, SIGFPE, SIGILL, SIGABRT };
static const unsigned kSignalCount = sizeof(kSignals) / sizeof(kSignals[0]);
static struct sigaction gPrevious[kSignalCount];
static bool gInstalled = false;
static volatile sig_atomic_t gInHandler = 0;

static void writeAll(int fd, const char* s)
{
    write(fd, s, strlen(s));
}

static void putStr(char* buf, size_t cap, size_t& len, const char* s)
{
    while (*s && len + 1 < cap) buf[len++] = *s++;
}

static void putDec(char* buf, size_t cap, size_t& len, long v)
{
    char tmp[24];
    int n = 0;
    bool neg = v < 0;
    unsigned long u = neg ? 0UL - (unsigned long)v : (unsigned long)v;
    do { tmp[n++] = (char)('0' + u % 10); u /= 10; } while (u && n < (int)sizeof(tmp));
    if (neg && len + 1 < cap) buf[len++] = '-';
    while (n && len + 1 < cap) buf[len++] = tmp[--n];
}

// Same text as printf's %p on Android: 0x and lowercase hex, no padding.
static void putPtr(char* buf, size_t cap, size_t& len, uintptr_t v)
{
    static const char digits[] = "0123456789abcdef";
    char tmp[2 * sizeof(uintptr_t)];
    int n = 0;
    do { tmp[n++] = digits[v & 0xf]; v >>= 4; } while (v && n < (int)sizeof(tmp));
    if (len + 2 < cap) { buf[len++] = '0'; buf[len++] = 'x'; }
    while (n && len + 1 < cap) buf[len++] = tmp[--n];
}

// Build the dump once, then write it to the one-shot file the UI shows after
// restart and append it to the durable history (the card requires
// crash_history.txt itself to carry pc/lr/sp/x0 and the maps).
static void writeReport(int sig, siginfo_t* si, void* ucRaw)
{
    if (!gDir[0])
        return;

    char buf[2048];
    size_t len = 0;
    putStr(buf, sizeof(buf), len, "signal=");
    putDec(buf, sizeof(buf), len, sig);
    putStr(buf, sizeof(buf), len, " code=");
    putDec(buf, sizeof(buf), len, si ? si->si_code : 0);
    putStr(buf, sizeof(buf), len, " fault_addr=");
    putPtr(buf, sizeof(buf), len, si ? (uintptr_t)si->si_addr : 0);
    putStr(buf, sizeof(buf), len, "\n");
#if defined(__aarch64__)
    ucontext_t* uc = (ucontext_t*)ucRaw;
    if (uc)
    {
        putStr(buf, sizeof(buf), len, "pc=");
        putPtr(buf, sizeof(buf), len, (uintptr_t)uc->uc_mcontext.pc);
        putStr(buf, sizeof(buf), len, " lr=");
        putPtr(buf, sizeof(buf), len, (uintptr_t)uc->uc_mcontext.regs[30]);
        putStr(buf, sizeof(buf), len, " sp=");
        putPtr(buf, sizeof(buf), len, (uintptr_t)uc->uc_mcontext.sp);
        putStr(buf, sizeof(buf), len, " x0=");
        putPtr(buf, sizeof(buf), len, (uintptr_t)uc->uc_mcontext.regs[0]);
        putStr(buf, sizeof(buf), len, "\n");
    }
#else
    (void)ucRaw;
#endif
    buf[len] = 0;

    char path[600];
    size_t pl = 0;
    putStr(path, sizeof(path), pl, gDir);
    putStr(path, sizeof(path), pl, "/native_crash.txt");
    path[pl] = 0;

    int fd = open(path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    if (fd >= 0)
    {
        writeAll(fd, buf);
        int mf = open("/proc/self/maps", O_RDONLY);
        if (mf >= 0)
        {
            char rd[1024];
            static char line[2048];
            int lineLen = 0;
            ssize_t n;
            while ((n = read(mf, rd, sizeof(rd))) > 0)
            {
                for (ssize_t i = 0; i < n; i++)
                {
                    char ch = rd[i];
                    if (lineLen < (int)sizeof(line) - 1)
                        line[lineLen++] = ch;
                    if (ch == '\n')
                    {
                        line[lineLen] = 0;
                        if (strstr(line, "jamesdsp"))
                            writeAll(fd, line);
                        lineLen = 0;
                    }
                }
            }
            close(mf);
        }
        close(fd);
    }

    // durable copy: append the same header lines to crash_history.txt
    pl = 0;
    putStr(path, sizeof(path), pl, gDir);
    putStr(path, sizeof(path), pl, "/crash_history.txt");
    path[pl] = 0;
    fd = open(path, O_WRONLY | O_CREAT | O_APPEND, 0600);
    if (fd >= 0)
    {
        writeAll(fd, "\n===== (native) =====\n");
        writeAll(fd, buf);
        close(fd);
    }
}

static void crashHandler(int sig, siginfo_t* si, void* ucRaw)
{
    // A second fault while recording: stop recording and let the signal go on.
    if (!gInHandler)
    {
        gInHandler = 1;
        writeReport(sig, si, ucRaw);
    }

    for (unsigned i = 0; i < kSignalCount; i++)
    {
        if (kSignals[i] != sig)
            continue;

        // Put the earlier handler back before calling it, so that if it
        // returns and the fault repeats, it is the one that sees it again,
        // not this one. In an app that is bionic's debuggerd handler: it
        // forks crash_dump, which writes the tombstone and fills
        // logcat -b crash, then kills. A hardware fault gets there with a
        // genuine fault context - a plain raise(sig) would arrive with
        // SI_TKILL and the kernel would take the ordinary-kill path, so no
        // tombstone and an empty crash buffer.
        const struct sigaction prev = gPrevious[i];
        sigaction(sig, &prev, nullptr);

        if (prev.sa_flags & SA_SIGINFO)
        {
            if (prev.sa_sigaction)
            {
                prev.sa_sigaction(sig, si, ucRaw);
                return;
            }
        }
        else if (prev.sa_handler != SIG_DFL && prev.sa_handler != SIG_IGN && prev.sa_handler)
        {
            prev.sa_handler(sig);
            return;
        }
        break;
    }

    // Nothing to pass it to: die the default way.
    signal(sig, SIG_DFL);
    raise(sig);
}

static void installCrashGuard(const char* dir)
{
    if (dir)
        strncpy(gDir, dir, sizeof(gDir) - 1);

    // Installing twice would make the first handler the "previous" one of
    // the second and send every crash round in a circle.
    if (gInstalled)
        return;
    gInstalled = true;

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = crashHandler;
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    sigemptyset(&sa.sa_mask);
    for (unsigned i = 0; i < kSignalCount; i++)
        sigaction(kSignals[i], &sa, &gPrevious[i]);
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_initCrashGuard(JNIEnv *env, jobject obj, jstring dir)
{
    const char* d = env->GetStringUTFChars(dir, nullptr);
    if (d)
    {
        installCrashGuard(d);
        env->ReleaseStringUTFChars(dir, d);
    }
}

// Test hook for the K11 acceptance only: dereferences null so the handler
// above must fire. Removed before release.
extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_testNativeCrash(JNIEnv *env, jobject obj)
{
    volatile int* p = (volatile int*)0;
    *p = 42;
}
