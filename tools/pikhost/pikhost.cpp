// pikhost - drives the script interpreter of an original PIKLIB/BlooMoo DLL.
//
// The DLL is loaded into this 32-bit process and bootstrapped just far enough
// for its own CNV loader and interpreter to work: no window (unless PIKHOST_WINDOW
// asks for one), no renderer, no message pump. Everything else (object creation, method dispatch, type
// conversion) is done by the original engine code.
//
// Protocol: one command per stdin line, replies on stdout, one line each.
// Text is passed through untouched as bytes, so the caller encodes it in the
// engine's code page (cp1250). Values in replies escape \ \n \r \t.
//
//   LOAD <path>     load a CNV file into the test scene    -> OK | ERR <why>
//   RUN <line>      run one script line ("OBJ^METHOD(...)") -> RES <type>\t<value> | RES -
//   GET <name>      read an object                         -> VAL <type>\t<value> | VAL -
//                   "I|V" reads V of the class instance I (7.2+), its own
//                   objects only; segments nest ("I|J|V")
//   TICK <ms>       advance the engine clock, run one timer frame
//   MOUSE <what> <x> <y>   with a window: MOVE, or DOWN and UP of the left button
//                                                          -> OK | ERR <why>
//   QUIT
//
// Asynchronous replies: "MSG <text>" for every message box the engine tries
// to show. A crash inside the engine is reported as "CRASH <code> <rva>" and
// ends the process, because the engine state cannot be trusted afterwards;
// with PIKHOST_HANG=<seconds>, so is a command that runs too long ("HANG <rva>").
//
// Environment: PIKHOST_TRACE=1 bootstrap steps on stderr, PIKHOST_HANG as
// above, PIKHOST_WINDOW=1 a hidden window with in-memory devices (devices.h), for
// ANIMO, IMAGE, SOUND, SEQUENCE and BUTTON, PIKHOST_CD=<dir> the CD path a leading $ in file names stands for
// (7.2 and later; by default empty, so $ paths are relative to the working
// directory, e.g. a CLASS DEF is read from common\classes there).
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stddef.h>
#include "devices.h"

// CXString changes size between engine generations and is passed by value, so
// its layout is measured at startup (measureString) instead of being declared:
//   PIKLIB 6.1         32 B  CXObject base, char * at +0x18
//   PIKLIB 7.1         12 B  vftable, length, char *
//   PIKLIB 7.2+, BM    16 B  vftable, length, capacity, char *
// A by-value string is always built by the engine's own constructor and then
// destroyed by the callee; strings the host receives it destroys itself.
template <int Size> struct XStr { DWORD words[Size / 4]; };
enum { MaxStringSize = 64 };
static int g_stringSize;     // sizeof(CXString) in this engine
static int g_stringText;     // offset of its char *

static HMODULE g_lib;
static void *(__cdecl *g_new)(size_t);
static void *g_scene;
static bool g_legacy;        // PIKLIB 6.x/7.1: CMC_Scene based, 3-argument runLine
static int g_toStringSlot = -1;
static int g_initSlot = -1;

// ---------------------------------------------------------------- symbols

// Finds an export named "<prefix>@..." (PIKLIB) or "<prefix>@BlooMooDLL@@..."
// (BlooMoo keeps the same names inside a namespace) whose remainder contains
// both fragments. The mangled tails differ between versions, the prefixes do not.
static FARPROC find(const char *prefix, const char *need1 = 0, const char *need2 = 0, const char **found = 0)
{
    BYTE *base = (BYTE *)g_lib;
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + ((IMAGE_DOS_HEADER *)base)->e_lfanew);
    IMAGE_DATA_DIRECTORY dir = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_EXPORT];
    IMAGE_EXPORT_DIRECTORY *ex = (IMAGE_EXPORT_DIRECTORY *)(base + dir.VirtualAddress);
    DWORD *names = (DWORD *)(base + ex->AddressOfNames);
    WORD *ordinals = (WORD *)(base + ex->AddressOfNameOrdinals);
    DWORD *functions = (DWORD *)(base + ex->AddressOfFunctions);
    size_t length = strlen(prefix);
    for (DWORD i = 0; i < ex->NumberOfNames; ++i) {
        const char *name = (const char *)(base + names[i]);
        if (strncmp(name, prefix, length) != 0) continue;
        const char *rest = name + length;
        if (rest[0] != '@' && strncmp(rest, "BlooMooDLL@@", 12) != 0) continue;
        if (need1 && !strstr(rest, need1)) continue;
        if (need2 && !strstr(rest, need2)) continue;
        if (found) *found = name;
        return (FARPROC)(base + functions[ordinals[i]]);
    }
    return 0;
}

static FARPROC require(const char *prefix, const char *need1 = 0, const char *need2 = 0)
{
    FARPROC f = find(prefix, need1, need2);
    if (!f) {
        printf("ERR missing export %s [%s] [%s]\n", prefix, need1 ? need1 : "", need2 ? need2 : "");
        fflush(stdout);
        ExitProcess(4);
    }
    return f;
}

// __thiscall is called as __fastcall(this, unused edx, ...): same register for
// `this`, same callee-cleaned stack.
typedef void *(__fastcall *CtorCStr)(void *, void *, const char *);
typedef void (__fastcall *Dtor)(void *, void *);

static void constructString(void *target, const char *s)
{
    static CtorCStr ctor = (CtorCStr)require("??0CXString", "QAE@PAD@Z");
    ctor(target, 0, s);
}

static void destroyString(void *target)
{
    static Dtor dtor = (Dtor)require("??1CXString");
    dtor(target, 0);
}

template <int Size> static XStr<Size> str(const char *s)
{
    XStr<Size> x = {};
    constructString(&x, s);
    return x;
}

static const char *stringText(const void *string)
{
    return *(const char *const *)((const BYTE *)string + g_stringText);
}

// Builds a string over a sentinel-filled buffer: the last overwritten word ends
// the object, and the word pointing at a copy of the text is its char *.
static bool measureString()
{
    static const char probe[] = "pikhost-probe";
    DWORD buffer[MaxStringSize / 4];
    for (int i = 0; i < MaxStringSize / 4; ++i) buffer[i] = 0xA5A5A5A5;
    constructString(buffer, probe);
    int last = -1;
    g_stringText = -1;
    for (int i = 0; i < MaxStringSize / 4; ++i) {
        if (buffer[i] != 0xA5A5A5A5) last = i;
        const char *text = (const char *)buffer[i];
        if (text != probe && !IsBadReadPtr(text, sizeof probe) && memcmp(text, probe, sizeof probe) == 0)
            g_stringText = i * 4;
    }
    destroyString(buffer);
    g_stringSize = (last + 1) * 4;
    return g_stringText >= 0 && g_stringText < g_stringSize;
}

// Calls fn<sizeof(CXString)> args for the sizes seen so far.
#define BY_STRING_SIZE(fn, args)                                                          \
    switch (g_stringSize) {                                                               \
    case 12: fn<12> args; break;                                                          \
    case 16: fn<16> args; break;                                                          \
    case 32: fn<32> args; break;                                                          \
    default: printf("ERR unsupported CXString size %d\n", g_stringSize); ExitProcess(4); \
    }

// Objects the engine may later delete must come from the engine's own heap.
static void *alloc(size_t n)
{
    void *p = g_new(n);
    memset(p, 0, n);
    return p;
}

// ---------------------------------------------------------------- output

static void putEscaped(const char *s)
{
    for (; s && *s; ++s) {
        switch (*s) {
        case '\\': fputs("\\\\", stdout); break;
        case '\n': fputs("\\n", stdout); break;
        case '\r': fputs("\\r", stdout); break;
        case '\t': fputs("\\t", stdout); break;
        default: fputc(*s, stdout);
        }
    }
}

static int WINAPI captureMessageBoxA(HWND, LPCSTR text, LPCSTR caption, UINT)
{
    fputs("MSG ", stdout);
    putEscaped(caption);
    fputs(": ", stdout);
    putEscaped(text);
    fputc('\n', stdout);
    fflush(stdout);
    return IDOK;
}

// Points every import of `original` in the DLL at `replacement`.
static void hookImport(FARPROC original, void *replacement)
{
    BYTE *base = (BYTE *)g_lib;
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + ((IMAGE_DOS_HEADER *)base)->e_lfanew);
    IMAGE_DATA_DIRECTORY dir = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_IMPORT];
    for (IMAGE_IMPORT_DESCRIPTOR *d = (IMAGE_IMPORT_DESCRIPTOR *)(base + dir.VirtualAddress); d->Name; ++d) {
        for (IMAGE_THUNK_DATA *t = (IMAGE_THUNK_DATA *)(base + d->FirstThunk); t->u1.Function; ++t) {
            if ((FARPROC)t->u1.Function != original) continue;
            DWORD old;
            VirtualProtect(&t->u1.Function, sizeof(DWORD), PAGE_READWRITE, &old);
            t->u1.Function = (DWORD)replacement;
            VirtualProtect(&t->u1.Function, sizeof(DWORD), old, &old);
        }
    }
}

// The engines' double frees went unnoticed on the heaps they were built for, while
// today's heap ends the process. A case is one short process, so nothing is freed.
static void __cdecl keepBlock(void *) {}

// PIKHOST_TRACE=1 prints every bootstrap step to stderr, for bringing up new engines.
static bool g_trace;

static void trace(const char *step, const void *detail = 0)
{
    if (!g_trace) return;
    fprintf(stderr, "pikhost: %s %p\n", step, detail);
    fflush(stderr);
}

// " <rva> [<rva>,...]": an instruction address, then stack words that point
// into the engine image - mostly return addresses, i.e. a rough call chain that
// can be resolved against the Ghidra listing. Addresses outside the image are
// printed as absolute values. Writes into `out` only, no heap and no locks, so
// the watchdog can use it while the main thread is stopped anywhere.
static void formatLocation(char *out, size_t size, DWORD ip, DWORD *stack)
{
    BYTE *base = (BYTE *)g_lib;
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + ((IMAGE_DOS_HEADER *)base)->e_lfanew);
    DWORD start = (DWORD)base, end = start + nt->OptionalHeader.SizeOfImage;
    size_t used = _snprintf(out, size, " %08lx", ip >= start && ip < end ? ip - start : ip);
    int found = 0;
    for (int i = 0; i < 512 && found < 12 && used + 10 < size; ++i) {
        if (IsBadReadPtr(stack + i, sizeof(DWORD))) break;
        DWORD word = stack[i];
        if (word > start + nt->OptionalHeader.SizeOfHeaders && word < start + nt->OptionalHeader.SizeOfCode + nt->OptionalHeader.BaseOfCode) {
            used += _snprintf(out + used, size - used, "%c%08lx", found ? ',' : ' ', word - start);
            ++found;
        }
    }
}

// "CRASH <code> <rva> [<rva>,...]"
static int reportCrash(EXCEPTION_POINTERS *e)
{
    DWORD *stack = (DWORD *)e->ContextRecord->Esp;
    if (!IsBadReadPtr(stack, 4 * sizeof(DWORD))) {
        char words[64];
        _snprintf(words, sizeof words, "esp %08lx %08lx %08lx %08lx", stack[0], stack[1], stack[2], stack[3]);
        trace(words);
    }
    char location[256];
    formatLocation(location, sizeof location, e->ContextRecord->Eip, stack);
    printf("CRASH %08lx%s\n", e->ExceptionRecord->ExceptionCode, location);
    fflush(stdout);
    return EXCEPTION_EXECUTE_HANDLER;
}

// PIKHOST_HANG=<seconds> arms a watchdog for every command. When one runs that
// long, the main thread is stopped where it is and "HANG <rva> [<rva>,...]"
// is written, the same location format as CRASH, then the process exits: the
// address of an engine loop without a debugger. The main thread may be stopped
// inside the CRT holding the stdout lock, so the line bypasses stdio.
static HANDLE g_mainThread;
static volatile LONG g_commandStart;     // GetTickCount when a command began, 0 when idle

static DWORD WINAPI watchdog(void *limit)
{
    DWORD milliseconds = (DWORD)(size_t)limit;
    for (;;) {
        Sleep(50);
        LONG start = g_commandStart;
        if (!start || GetTickCount() - (DWORD)start < milliseconds) continue;
        SuspendThread(g_mainThread);
        CONTEXT context = {};
        context.ContextFlags = CONTEXT_CONTROL;
        char line[288] = "HANG";
        if (GetThreadContext(g_mainThread, &context))
            formatLocation(line + 4, sizeof line - 6, context.Eip, (DWORD *)context.Esp);
        strcat(line, "\n");
        DWORD written;
        WriteFile(GetStdHandle(STD_OUTPUT_HANDLE), line, (DWORD)strlen(line), &written, 0);
        ExitProcess(6);
    }
}

static void startWatchdog()
{
    const char *seconds = getenv("PIKHOST_HANG");
    double limit = seconds ? atof(seconds) : 0;
    if (limit <= 0) return;
    DuplicateHandle(GetCurrentProcess(), GetCurrentThread(), GetCurrentProcess(), &g_mainThread,
                    THREAD_SUSPEND_RESUME | THREAD_GET_CONTEXT, FALSE, 0);
    CreateThread(0, 0, watchdog, (void *)(size_t)(limit * 1000), 0, 0);
}

// ---------------------------------------------------------------- engine

static void callIfPresent(const char *prefix, const char *need)
{
    FARPROC f = find(prefix, need);
    trace(prefix, f);
    if (f) ((void(__cdecl *)())f)();
}

// Prints "<type>\t<value>" for an engine object, using its virtual toString.
static void putObject(void *object)
{
    typedef int(__fastcall * GetType)(void *, void *);
    typedef void *(__cdecl * TypeToString)(void *, int);
    typedef void *(__fastcall * ToString)(void *, void *, void *);
    static GetType getType = (GetType)require("?getType@CMC_Object", "QAEHXZ");
    static TypeToString typeToString = (TypeToString)require("?typeToString@CMC_Object");

    DWORD type[MaxStringSize / 4] = {}, value[MaxStringSize / 4] = {};
    typeToString(type, getType(object, 0));
    ((ToString)((*(void ***)object)[g_toStringSlot]))(object, 0, value);
    putEscaped(stringText(type));
    fputc('\t', stdout);
    putEscaped(stringText(value));
    destroyString(type);
    destroyString(value);
}

template <int Size> static void getSceneObject(const char *name, void **object)
{
    typedef void *(__fastcall * GetObject)(void *, void *, XStr<Size>);
    *object = ((GetObject)require("?getObject@CMC_Scene", "VCXString"))(g_scene, 0, str<Size>(name));
}

static void *getObject(const char *name)
{
    if (FARPROC f = find("?getObject@CMC_ObjectsContainer", "PAD@Z"))
        return ((void *(__fastcall *)(void *, void *, const char *))f)(g_scene, 0, name);
    void *object;
    BY_STRING_SIZE(getSceneObject, (name, &object));
    return object;
}

static BYTE *skipJump(BYTE *code)
{
    return code[0] == 0xE9 ? code + 5 + *(int *)(code + 1) : code;
}

// Offset of the field an exported one-line getter returns. In every 7.2+
// engine these are "mov eax,[ecx+XX]; ret", possibly behind an
// incremental-linking jmp:
//   CMC_Object::getScene                0x38 (7.2), 0x3c (8, BlooMoo)
//   CMC_ObjectsContainer::getParent     the lookup parent
//   CMC_ObjectsContainer::getWindow     0x54 (7.2), 0x58 (8), 0x5c (BlooMoo)
static int getterOffset(const char *prefix)
{
    BYTE *code = (BYTE *)find(prefix);
    if (!code) return -1;
    code = skipJump(code);
    // The unoptimised PIKLIB 6.1 build keeps `this` on the stack and loads it back.
    static const BYTE frame[] = { 0x55, 0x8B, 0xEC, 0x51, 0x89, 0x4D, 0xFC, 0x8B, 0x45, 0xFC };
    if (memcmp(code, frame, sizeof frame) == 0) {
        code += sizeof frame;
        return code[0] != 0x8B ? -1 : code[1] == 0x40 ? code[2] : code[1] == 0x80 ? *(int *)(code + 2) : -1;
    }
    if (code[0] == 0x8B && code[1] == 0x81 && code[6] == 0xC3) return *(int *)(code + 2);
    return code[0] == 0x8B && code[1] == 0x41 && code[3] == 0xC3 ? code[2] : -1;
}

// CPath::resolveFileName(CWindow *, CXString) expands a leading $ or & with
// the window's CD path (a CXString in CWindow) in PIKLIB 7.2 and some PIKLIB 8
// builds, and CMC_Class::getClassPath passes it "$COMMON\CLASSES\<DEF>" with
// the scene's window on every NEW. The scene has no window, and giving it one
// sends other objects into it, so only this call gets a stand-in: a zeroed
// CWindow whose CD path is empty, which leaves the path relative to the
// working directory, as the newer builds do. The function is detoured: its
// first instructions move to a trampoline, and a NULL window argument is
// swapped on the way in.
static void *g_fakeWindow;
static BYTE *g_resolveTrampoline;

static __declspec(naked) void resolveFileNameShim()
{
    __asm {
        cmp dword ptr [esp + 8], 0      // [esp+4] result, [esp+8] window
        jne pass
        mov eax, g_fakeWindow
        mov dword ptr [esp + 8], eax
    pass:
        jmp g_resolveTrampoline
    }
}

// Length of whole instructions to move, for the prologues seen in the engines:
//   6A FF 68 imm32        push -1; push handler
//   83 EC xx 53 55        sub esp,xx; push ebx; push ebp
//   51 8B 44 24 xx        push ecx; mov eax,[esp+xx]
//   53 56 8B F1 33 DB     push ebx; push esi; mov esi,ecx; xor ebx,ebx
//   8B 44 24 xx 83 EC xx  mov eax,[esp+xx]; sub esp,xx
//   55 8B EC 6A FF        push ebp; mov ebp,esp; push -1 (unoptimised 6.1 build)
static int prologueLength(const BYTE *code)
{
    if (code[0] == 0x8B && code[1] == 0x44 && code[2] == 0x24 && code[4] == 0x83 && code[5] == 0xEC) return 7;
    if (code[0] == 0x55 && code[1] == 0x8B && code[2] == 0xEC && code[3] == 0x6A && code[4] == 0xFF) return 5;
    if (code[0] == 0x6A && code[1] == 0xFF && code[2] == 0x68) return 7;
    if (code[0] == 0x83 && code[1] == 0xEC && code[3] == 0x53 && code[4] == 0x55) return 5;
    if (code[0] == 0x51 && code[1] == 0x8B && code[2] == 0x44 && code[3] == 0x24) return 5;
    if (code[0] == 0x53 && code[1] == 0x56 && code[2] == 0x8B && code[3] == 0xF1 && code[4] == 0x33 && code[5] == 0xDB) return 6;
    return 0;
}

// Sends every call of `code` to `shim`; returns the trampoline that runs the
// original (its moved prologue, then a jump back), or 0 for an unknown prologue.
static BYTE *detour(BYTE *code, void *shim)
{
    int length = prologueLength(code);
    if (!length) return 0;
    BYTE *trampoline = (BYTE *)VirtualAlloc(0, 16, MEM_COMMIT | MEM_RESERVE, PAGE_EXECUTE_READWRITE);
    memcpy(trampoline, code, length);
    trampoline[length] = 0xE9;
    *(int *)(trampoline + length + 1) = (int)(code + length) - (int)(trampoline + length + 5);
    DWORD old;
    VirtualProtect(code, 5, PAGE_EXECUTE_READWRITE, &old);
    code[0] = 0xE9;
    *(int *)(code + 1) = (int)(BYTE *)shim - (int)(code + 5);
    VirtualProtect(code, 5, old, &old);
    FlushInstructionCache(GetCurrentProcess(), code, 5);
    return trampoline;
}

// Where CWindow::getCDPath reads the CD path, the root that a leading $ or &
// in a file name stands for (so "$COMMON\CLASSES\X" is <CD>COMMON\CLASSES\X).
// Read off the getter's first load; a CXString is vftable, length, capacity,
// text, and the copy starts with the capacity:
//   8B 45 xx / 8B 43 xx / 8B 83 imm32   field of the window: 7.2 0x64,
//                                       older PIKLIB 8 0x60/0x68/0x80
//   A1 imm32                            global, capacity at imm32 (PIKLIB 8)
//   68 imm32                            global string pushed for a copy (BlooMoo)
static int g_cdPathField = -1;
static BYTE *g_cdPathGlobal;

static void locateCdPath()
{
    BYTE *code = (BYTE *)find("?getCDPath@CWindow");
    if (!code) return;
    code = skipJump(code);
    for (int i = 0; i < 24; ++i) {
        if (code[i] == 0xA1) { g_cdPathGlobal = *(BYTE **)(code + i + 1) - 8; break; }
        if (code[i] == 0x68) { g_cdPathGlobal = *(BYTE **)(code + i + 1); break; }
        if (code[i] == 0x8B && (code[i + 1] == 0x45 || code[i + 1] == 0x43)) { g_cdPathField = code[i + 2] - 8; break; }
        if (code[i] == 0x8B && code[i + 1] == 0x83) { g_cdPathField = *(int *)(code + i + 2) - 8; break; }
    }
    trace("CD path field", (void *)(size_t)g_cdPathField);
    trace("CD path global", g_cdPathGlobal);
}

// PIKHOST_CD sets the CD path, so cases can load classes and other $ files
// from a game's own folders. Unset, it is empty and $ paths stay relative to
// the working directory. The engine appends to it without a separator.
static void setCdPath(void *target)
{
    static char path[MAX_PATH + 2];
    const char *value = getenv("PIKHOST_CD");
    if (value && *value && !path[0]) {
        _snprintf(path, MAX_PATH, "%s", value);
        size_t n = strlen(path);
        if (path[n - 1] != '\\' && path[n - 1] != '/') path[n] = '\\';
    }
    constructString(target, path);
}

static void hookResolveFileName()
{
    BYTE *code = (BYTE *)find("?resolveFileName@CPath", "PAVCWindow");
    int cdPath = g_cdPathField;
    if (!code || cdPath < 0) return;
    code = skipJump(code);
    g_fakeWindow = alloc(0x1000);
    setCdPath((BYTE *)g_fakeWindow + cdPath);
    g_resolveTrampoline = detour(code, resolveFileNameShim);
    trace("resolveFileName detour", g_resolveTrampoline);
}

// ~CMC_Behaviour takes the behaviour off the timer of its scene's window:
// CXTimer::remove(scene->window->timer, this), with no NULL check. With no
// window every behaviour the engine destroys takes the process down; in a game
// that is the temporary behaviour of an inline @IF branch or @LOOP body, freed
// after some runs, e.g. one leaving through @RETURN. The scene gets a stand-in
// window for the duration of the destructor only (a permanent one would send
// other objects into it): every field of it points at a stand-in timer, every
// field of which points at a zeroed block, so whatever offsets a build uses,
// the timer's list reads as empty and remove returns.
static void *g_timerWindow;
static BYTE *g_destructorTrampoline;
static int g_sceneField = -1, g_windowField = -1;

static __declspec(naked) void behaviourDestructorShim()
{
    __asm {
        push ebx
        push esi
        mov esi, ecx                    // this
        mov eax, g_sceneField
        mov ebx, dword ptr [esi + eax]  // scene
        test ebx, ebx
        jz plain
        mov eax, g_windowField
        push dword ptr [ebx + eax]      // its window, restored below
        cmp dword ptr [ebx + eax], 0
        jne call_it
        mov edx, g_timerWindow
        mov dword ptr [ebx + eax], edx
    call_it:
        mov ecx, esi
        call dword ptr [g_destructorTrampoline]
        mov eax, g_windowField
        pop dword ptr [ebx + eax]
        pop esi
        pop ebx
        ret
    plain:
        mov ecx, esi
        pop esi
        pop ebx
        jmp dword ptr [g_destructorTrampoline]
    }
}

static void hookBehaviourDestructor()
{
    BYTE *code = (BYTE *)find("??1CMC_Behaviour");
    g_sceneField = getterOffset("?getScene@CMC_Object");
    g_windowField = getterOffset("?getWindow@CMC_ObjectsContainer");
    if (!code || g_sceneField < 0 || g_windowField < 0) return;
    void **zero = (void **)alloc(0x400), **timer = (void **)alloc(0x400), **window = (void **)alloc(0x1000);
    for (int i = 0; i < 0x100; ++i) timer[i] = zero;
    for (int i = 0; i < 0x400; ++i) window[i] = timer;
    g_timerWindow = window;
    g_destructorTrampoline = detour(skipJump(code), behaviourDestructorShim);
    trace("~CMC_Behaviour detour", g_destructorTrampoline);
}

// ---------------------------------------------------------------- window

// PIKHOST_WINDOW=1 gives the scene a real CWindow, for the types that draw or play: ANIMO,
// IMAGE, BUTTON, SEQUENCE, SOUND ... Every engine has a constructor that takes an existing
// HWND; it gets a hidden one, and the devices behind it are the stand-ins of devices.h.
static void *g_window;
static void *g_application;             // its CApplication

// Calls a __thiscall function with `count` words of arguments, for signatures that differ
// between versions. The callee removes them.
static __declspec(naked) void *__cdecl callThis(FARPROC function, void *self, const DWORD *words, int count)
{
    __asm {
        push ebp
        mov ebp, esp
        push esi
        mov ecx, [ebp + 20]
        mov esi, [ebp + 16]
    next:
        test ecx, ecx
        jz call_it
        push dword ptr [esi + ecx * 4 - 4]
        dec ecx
        jmp next
    call_it:
        mov ecx, [ebp + 12]
        call dword ptr [ebp + 8]
        mov esi, [ebp - 4]
        mov esp, ebp
        pop ebp
        ret
    }
}

// Before BlooMoo a frame does nothing while the window is not the active one. Windows
// says so in a message; here the flag is set by hand, where CWindow::Tick tests it:
//   80 BE imm32 01               cmp byte ptr [esi+imm32], 1
//   33 C9 8A 88 imm32 83 F9 01   xor ecx,ecx; mov cl,[eax+imm32]; cmp ecx,1 (unoptimised 6.1 build)
static void activateWindow()
{
    BYTE *code = skipJump((BYTE *)require("?Tick@CWindow"));
    for (int i = 0; i < 0xC0; ++i) {
        int field = code[i] == 0x80 && code[i + 1] == 0xBE && code[i + 6] == 1 ? *(int *)(code + i + 2)
                  : code[i] == 0x8A && code[i + 1] == 0x88 && code[i + 6] == 0x83 && code[i + 8] == 1 ? *(int *)(code + i + 2) : 0;
        if (field <= 0 || field >= 0x1000) continue;
        *((BYTE *)g_window + field) = 1;
        trace("active flag", (void *)(size_t)field);
        return;
    }
}

// A frame also redraws the window, which some versions cannot do without a background and
// music of the scene. Nobody looks at the picture, so the window gets a copy of its
// function table where Redraw does nothing.
static void skipRedraw()
{
    const char *name = 0;
    BYTE *redraw = (BYTE *)find("?Redraw@CWindow", 0, 0, &name);
    if (!redraw) return;
    static void *table[0x80];
    void **original = *(void ***)g_window;
    for (int i = 0; i < 0x80 && !IsBadReadPtr(original + i, sizeof(void *)); ++i) {
        table[i] = original[i];
        if (!IsBadReadPtr(original[i], 5) && skipJump((BYTE *)original[i]) == skipJump(redraw)) {
            // Called with `this` in ecx, so the stub only has to drop the arguments.
            static BYTE stub[] = { 0x33, 0xC0, 0xC2, 0x00, 0x00 };      // xor eax,eax; ret n
            stub[3] = strstr(name, "XZ") ? 0 : 4;
            DWORD old;
            VirtualProtect(stub, sizeof stub, PAGE_EXECUTE_READWRITE, &old);
            table[i] = stub;
            trace("Redraw slot", (void *)(size_t)i);
        }
    }
    *(void ***)g_window = table;
}

static BOOL WINAPI noMessage(LPMSG, HWND, UINT, UINT, UINT) { return FALSE; }

// The cursor of the engine; the real one belongs to whoever sits at the computer.
static POINT g_cursor;
static BOOL WINAPI fakeSetCursorPos(int x, int y) { g_cursor.x = x; g_cursor.y = y; return TRUE; }
static BOOL WINAPI fakeGetCursorPos(POINT *out) { *out = g_cursor; return TRUE; }
static BOOL WINAPI fakeClipCursor(const RECT *) { return TRUE; }
static int WINAPI fakeShowCursor(BOOL) { return 0; }

static void hookDevices()
{
    HMODULE user = GetModuleHandleA("user32.dll");
    hookImport(GetProcAddress(user, "PeekMessageA"), noMessage);
    hookImport(GetProcAddress(user, "SetCursorPos"), fakeSetCursorPos);
    hookImport(GetProcAddress(user, "GetCursorPos"), fakeGetCursorPos);
    hookImport(GetProcAddress(user, "ClipCursor"), fakeClipCursor);
    hookImport(GetProcAddress(user, "ShowCursor"), fakeShowCursor);
    HMODULE kernel = GetModuleHandleA("kernel32.dll"), winmm = GetModuleHandleA("winmm.dll");
    hookImport(GetProcAddress(GetModuleHandleA("ddraw.dll"), "DirectDrawCreateEx"), fakeDirectDrawCreateEx);
    hookImport(GetProcAddress(GetModuleHandleA("dsound.dll"), (LPCSTR)11), fakeDirectSoundCreate8);
    hookImport(GetProcAddress(GetModuleHandleA("dinput8.dll"), "DirectInput8Create"), fakeDirectInput8Create);
    if (HMODULE ole = GetModuleHandleA("ole32.dll")) hookImport(GetProcAddress(ole, "CoCreateInstance"), noClass);
    hookImport(GetProcAddress(kernel, "CreateThread"), fakeCreateThread);
    hookImport(GetProcAddress(kernel, "QueryPerformanceCounter"), fakeCounter);
    hookImport(GetProcAddress(kernel, "QueryPerformanceFrequency"), fakeFrequency);
    hookImport(GetProcAddress(winmm, "timeSetEvent"), fakeTimeSetEvent);
    hookImport(GetProcAddress(winmm, "timeKillEvent"), fakeTimeKillEvent);
    hookImport(GetProcAddress(winmm, "timeGetTime"), fakeTimeGetTime);
}

static void createWindow()
{
    hookDevices();
    WNDCLASSA type = {};
    type.lpfnWndProc = DefWindowProcA;
    type.hInstance = GetModuleHandleA(0);
    type.lpszClassName = "pikhost";
    RegisterClassA(&type);
    HWND handle = CreateWindowExA(0, "pikhost", "", WS_POPUP, 0, 0, ScreenWidth, ScreenHeight, 0, 0, type.hInstance, 0);

    const char *name = 0;
    FARPROC ctor = find("??0CWindow", "PAUHWND__", 0, &name);
    if (!ctor) return;
    trace(name, ctor);
    // The arguments in the order of the signature: HWND, then what the version has of
    // command line, language, size, icon, some paths and a flag for use inside an editor,
    // which leaves out the mouse and its thread.
    DWORD words[64] = {};
    int count = 0;
    words[count++] = (DWORD)handle;
    void *commandLine = alloc(0x400);
    ((CtorCStr)require("??0CCommandLine6", "QAE@PAD@Z"))(commandLine, 0, "");
    if (strstr(name, "PAVCCommandLine6")) words[count++] = (DWORD)commandLine;
    if (strstr(name, "PAVCLanguageOSVer")) {
        void *language = alloc(0x400);
        ((void *(__fastcall *)(void *, void *))require("??0CLanguageOSVer", "QAE@XZ"))(language, 0);
        words[count++] = (DWORD)language;
    }
    words[count++] = ScreenWidth;
    words[count++] = ScreenHeight;
    if (strstr(name, "PAUHICON__")) words[count++] = 0;
    if (const char *strings = strstr(name, "VCXString")) {
        // Repeated types are digits in a mangled name: "VCXString@1@55_N" is three strings.
        int number = 1;
        for (const char *c = strrchr(strings, '@') - 1; c > strings && *c != '@'; --c)
            if (*c >= '2' && *c <= '9') ++number;
        while (number--) {
            constructString(&words[count], "");
            count += g_stringSize / 4;
        }
    }
    if (strstr(name, "_N@Z")) words[count++] = 1;
    g_window = alloc(0x1000);
    callThis(ctor, g_window, words, count);
    trace("window", g_window);
    activateWindow();
    skipRedraw();
    if (FARPROC create = find("?CreateSurface@CWindow")) {
        const char *signature = 0;
        find("?CreateSurface@CWindow", 0, 0, &signature);
        DWORD none = 0;
        void *result = callThis(create, g_window, &none, strstr(signature, "HXZ") ? 0 : 1);
        trace("CreateSurface", result);
    }

    // The later constructors do this themselves; a second call returns the same device.
    ((void *(__cdecl *)(void *))require("?CreateDirectSoundInterface@CSound4"))(g_window);

    // CApplication(window, INI name, archive name, command line [, instance [, path]]),
    // which makes itself the application of the window.
    ctor = find("??0CApplication", "PAVCWindow", "PAVCCommandLine6", &name);
    if (!ctor) return;
    memset(words, 0, sizeof words);
    count = 0;
    words[count++] = (DWORD)g_window;
    for (int i = 0; i < 2; ++i, count += g_stringSize / 4) constructString(&words[count], "");
    words[count++] = (DWORD)commandLine;
    if (const char *instance = strstr(name, "PAUHINSTANCE__")) {
        words[count++] = (DWORD)type.hInstance;
        if (strstr(instance, "@1@Z")) {
            constructString(&words[count], "");
            count += g_stringSize / 4;
        }
    }
    g_application = alloc(0x400);
    callThis(ctor, g_application, words, count);
    trace("application", g_application);
    // Set when the application starts; every CUnit6 hooks its own resources to it.
    int general = getterOffset("?getGeneralResourcesManager@CApplication");
    FARPROC resources = find("??0CResourcesManager", "PAVCWindow");
    void *manager = alloc(0x100);
    if (resources) ((void *(__fastcall *)(void *, void *, void *))resources)(manager, 0, g_window);
    else ((void *(__fastcall *)(void *, void *))require("??0CResourcesManager", "QAE@XZ"))(manager, 0);
    if (general > 0) *(void **)((BYTE *)g_application + general) = manager;
}

// The member of `object` that points at an instance of the given class.
static void *findMember(void *object, const char *vtable)
{
    void *table = (void *)find(vtable);
    for (int i = 0; table && object && i < 0x100; ++i) {
        void **member = ((void ***)object)[i];
        if (member && !IsBadReadPtr(member, sizeof(void *)) && *member == table) return member;
    }
    return 0;
}

// TIMER. CMC_Timer keeps the window of the container it is built in and adds
// itself to the window's CXTimer when ELAPSE is set; enable, pause, reset and
// the destructor go through that same window later. In a game CWindow pumps
// CXTimer::domodal every frame, which fires every entry whose next period is
// due by GetTickCount, at most once per call.
//
// Here a real CXTimer is built (its constructor ignores the window), and the
// scene gets a stand-in window for the duration of the CMC_Timer constructor
// only, every field of which points at that timer. The engine's GetTickCount
// is a clock that moves only on TICK <ms>, which then runs one domodal: one
// frame that took <ms>. So a timer fires at the same TICKs on every run.
static void *g_clock;                   // the CXTimer
static void *g_clockWindow;
static BYTE *g_timerTrampoline;

static DWORD WINAPI virtualTickCount() { return g_now; }

static __declspec(naked) void timerConstructorShim()
{
    __asm {
        push ebx
        mov ebx, dword ptr [esp + 8]    // container
        test ebx, ebx
        jz plain
        mov eax, g_windowField
        push dword ptr [ebx + eax]      // its window, restored below
        cmp dword ptr [ebx + eax], 0
        jne call_it
        mov edx, g_clockWindow
        mov dword ptr [ebx + eax], edx
    call_it:
        push dword ptr [esp + 16]       // definition element
        push ebx                        // container
        call dword ptr [g_timerTrampoline]  // ecx is still this; returns it in eax
        mov edx, g_windowField
        pop dword ptr [ebx + edx]
        pop ebx
        ret 8
    plain:
        pop ebx
        jmp dword ptr [g_timerTrampoline]
    }
}

// PIKLIB 6.1 and 7.1 pass the window to CMC_Timer(window, scene, element), so
// there only a NULL argument is swapped; the timer keeps it for its later calls.
static __declspec(naked) void legacyTimerConstructorShim()
{
    __asm {
        cmp dword ptr [esp + 4], 0      // window
        jne pass
        mov eax, g_clockWindow
        mov dword ptr [esp + 4], eax
    pass:
        jmp g_timerTrampoline           // ecx is still this
    }
}

static void hookTimer()
{
    BYTE *ctor = (BYTE *)(g_legacy ? find("??0CMC_Timer", "PAVCWindow", "PAVCMElement")
                                   : find("??0CMC_Timer", "PAVCMC_ObjectsContainer", "PAVCMElement"));
    FARPROC clockCtor = find("??0CXTimer", "PAVCWindow");
    bool *enabled = (bool *)find("?enabled@CXTimer", "0_NA");       // 7.2 and later
    if (!ctor || !clockCtor || !find("?domodal@CXTimer")) return;
    if (!g_legacy && (!enabled || g_windowField < 0)) return;
    if (g_window && (g_clock = findMember(g_window, "??_7CXTimer"))) {
        if (enabled) *enabled = true;
        trace("window timer", g_clock);
        return;
    }
    g_clock = alloc(0x100);
    ((void *(__fastcall *)(void *, void *, void *))clockCtor)(g_clock, 0, 0);
    if (enabled) *enabled = true;
    void **window = (void **)alloc(0x1000);
    for (int i = 0; i < 0x400; ++i) window[i] = g_clock;
    g_clockWindow = window;
    g_timerTrampoline = detour(skipJump(ctor), g_legacy ? legacyTimerConstructorShim : timerConstructorShim);
    trace("CMC_Timer detour", g_timerTrampoline);
    if (!g_timerTrampoline) g_clock = 0;
}

// BlooMoo seeds ARRAY^RANDOMFILL and RAND^GETPLENTY from CHiResTimer::timer, which
// the application initializes at startup; before that its frequency is 0 and the
// read divides by it. BlooMoo WEB exports neither the timer nor its Init: there the
// address is read off CXRandom::random (push esi; push edi; mov ecx,timer; call),
// and the fields Init sets are written by hand.
static void initHiResTimer()
{
    BYTE *timer = (BYTE *)find("?timer@CHiResTimer");
    FARPROC init = find("?Init@CHiResTimer");
    if (timer && init) {
        ((bool(__fastcall *)(void *, void *))init)(timer, 0);
    } else if (BYTE *code = (BYTE *)find("?random@CXRandom", "SAHH@Z")) {
        code = skipJump(code);
        if (code[0] != 0x56 || code[1] != 0x57 || code[2] != 0xB9 || code[7] != 0xE8) return;
        timer = *(BYTE **)(code + 3);
        LARGE_INTEGER now;
        QueryPerformanceCounter(&now);
        QueryPerformanceFrequency((LARGE_INTEGER *)(timer + 0x10));
        *(LARGE_INTEGER *)(timer + 0x08) = now;
        *(LARGE_INTEGER *)(timer + 0x18) = now;
    }
    trace("CHiResTimer", timer);
}

// What the engine's own mouse polling calls for an event (CDXMouse::flushSignals from
// PIKLIB 8 on, the window procedure before it).
static void commandMouse(const char *arguments)
{
    char what[8] = "";
    int x = 0, y = 0;
    const char *function = 0;
    if (sscanf(arguments, "%7s %d %d", what, &x, &y) == 3)
        function = strcmp(what, "MOVE") == 0 ? "?OnMouseMove@CWindow"
                 : strcmp(what, "DOWN") == 0 ? "?OnLButtonDown@CWindow"
                 : strcmp(what, "UP") == 0 ? "?OnLButtonUp@CWindow" : 0;
    if (!function || !g_window) {
        puts(g_window ? "ERR MOUSE MOVE|DOWN|UP x y" : "ERR no window");
        return;
    }
    g_cursor.x = x;
    g_cursor.y = y;
    DWORD words[] = { (DWORD)x, (DWORD)y, 0 };      // CXPoint, and 0: not from the non-client area
    callThis(require(function), g_window, words, 3);
    puts("OK");
}

static void commandTick(const char *ms)
{
    if (!g_clock) {
        puts("ERR no timer in this engine");
        return;
    }
    DWORD elapsed = strtoul(ms, 0, 10);
    if (g_window) {
        // The frame of a game: timers, animations and sounds, in the engine's own order.
        advanceDevices(elapsed);
        callThis(require("?Tick@CWindow"), g_window, 0, 0);
    } else {
        g_now += elapsed;
        ((int(__fastcall *)(void *, void *))require("?domodal@CXTimer"))(g_clock, 0);
    }
    puts("OK");
}

template <int Size> static void createElement(void *element, const char *name)
{
    typedef void *(__fastcall * Ctor)(void *, void *, XStr<Size>);
    ((Ctor)require("??0CMElement", "QAE@VCXString"))(element, 0, str<Size>(name));
}

static void createLegacySceneTables(void *owner);

// The real scene: always in PIKLIB 6.1 and 7.1, elsewhere only with a window, which its
// constructor needs for the default CUnit6. It reads its name and properties from an element.
static void constructScene(void *scene, void *owner, const char *name)
{
    void *element = alloc(0x400);
    BY_STRING_SIZE(createElement, (element, name));
    ((void *(__fastcall *)(void *, void *, void *, void *, void *, int))require("??0CMC_Scene", "PAVCMElement"))(scene, 0, g_window, owner, element, 0);
    if (g_legacy) createLegacySceneTables(scene);
    trace(name, scene);
}

// Where CApplication keeps the application of the scripts, read off its frame function:
//   8B 49|4B|4E xx, then 85 C9 | 33 DB 3B CB | 3B CF     mov ecx,[this+xx] and a test for 0
//   83 78 xx 00                                         cmp [eax+xx],0 (unoptimised 6.1 build)
static int scriptApplicationField()
{
    BYTE *code = skipJump((BYTE *)require("?domodal@CApplication"));
    for (int i = 0; i < 0x40; ++i) {
        BYTE *c = code + i;
        if (c[0] == 0x83 && c[1] == 0x78 && c[3] == 0) return c[2];
        if (c[0] == 0x8B && (c[1] == 0x49 || c[1] == 0x4B || c[1] == 0x4E)
            && ((c[3] == 0x85 && c[4] == 0xC9) || (c[3] == 0x33 && c[5] == 0x3B) || (c[3] == 0x3B && c[4] == 0xCF))) return c[2];
    }
    return -1;
}

// Application, episode and scene are all a CMC_Scene that knows its current element. A
// SEQUENCE walks from the application down to the scene, to play the ANIMO objects there.
static void *constructScenes()
{
    void *application = alloc(0x1000), *episode = alloc(0x1000);
    constructScene(application, 0, "PIKHOST_APPLICATION");
    constructScene(episode, application, "PIKHOST_EPISODE");
    constructScene(g_scene, episode, "PIKHOST");
    int current = getterOffset("?getCurrentScene@CMC_Scene"), field = scriptApplicationField();
    if (current < 0) current = 0x164;       // three PIKLIB 6.1 builds do not export it
    *(void **)((BYTE *)application + current) = episode;
    *(void **)((BYTE *)episode + current) = g_scene;
    if (field > 0) *(void **)((BYTE *)g_application + field) = application;
    trace("script application field", (void *)(size_t)field);
    return application;
}

static void __fastcall noBackground(void *) {}

template <int Size> static void constructUnit(void *unit)
{
    typedef void *(__fastcall * Ctor)(void *, void *, void *, XStr<Size>);
    ((Ctor)require("??0CUnit6", "PAVCWindow"))(unit, 0, g_window, str<Size>("PIKHOST"));
}

// CMC_Scene::initialize looks up the unit named after the scene; graphics and sounds take
// their resources from it.
static void setSceneUnit()
{
    void *unit = 0;
    if (FARPROC defaultUnit = find("?getDefUnit@CMC_Scene")) unit = ((void *(__cdecl *)())defaultUnit)();
    if (!unit) {
        unit = alloc(0x400);
        BY_STRING_SIZE(constructUnit, (unit));
    }
    int field = getterOffset("?getUnit@CMC_Scene");
    if (FARPROC set = find("?setUnit@CMC_Scene")) ((void(__fastcall *)(void *, void *, void *))set)(g_scene, 0, unit);
    else if (field > 0) *(void **)((BYTE *)g_scene + field) = unit;
    trace("scene unit", unit);

    // What starting a scene does: the unit becomes active, without which no button reacts,
    // and listens to the mouse, which is how dragging works.
    const char *name = 0;
    FARPROC initialize = find("?initialize@CUnit6", 0, 0, &name);
    if (!initialize) return;
    DWORD words[3] = { 0, (DWORD)g_scene, 0 };      // [data of the unit,] scene, previous scene
    bool withData = strstr(name, "PAVCUnitData") != 0;
    if (withData) words[0] = (DWORD)alloc(0x400);
    // It also loads the background, which a case does not have; one PIKLIB 8 build crashes then.
    void ***table = (void ***)unit, **original = *table, *copy[0x60];
    BYTE *background = (BYTE *)find("?setBackground@CUnit6", "UAEXXZ");
    for (int i = 0; background && i < 0x60 && !IsBadReadPtr(original + i, sizeof(void *)); ++i) {
        copy[i] = original[i];
        if (IsBadReadPtr(original[i], 5) || skipJump((BYTE *)original[i]) != skipJump(background)) continue;
        copy[i] = (void *)noBackground;
        *table = copy;
    }
    callThis(initialize, unit, words + !withData, 2 + withData);
    *table = original;
    // Done after the first redraw of a scene; before it a button does not light up.
    if (FARPROC update = find("?onInitialUpdate@CUnit6")) callThis(update, unit, 0, 0);
    trace("unit initialized");
}

// The scene gets an empty application container above it, as in a game.
// @RETURN stores __RETURN__ with the owner of the container the line runs in,
// which for a top-level RUN is the scene's owner; the caller then looks it up
// in the scene, and finds it only through the scene's lookup parent.
//
// A game scene is its own scene: the CMC_Scene constructor ends with getScene
// = this. CMC_ObjectsContainer::resolve builds every CLASS with getScene() of
// the container, and an instance looks names up in that. The real constructor
// cannot run here (its default CUnit6 reads the window), so the field is set
// by hand; left as the application, instances would see nothing of the scene.
template <int Size> static void createContainer(FARPROC ctor)
{
    typedef void *(__fastcall * Ctor)(void *, void *, void *, void *, XStr<Size>, int);
    void *application = alloc(0x1000);
    if (g_window) {
        application = constructScenes();
    } else {
        ((Ctor)ctor)(application, 0, 0, 0, str<Size>("PIKHOST_APPLICATION"), 0);
        ((Ctor)ctor)(g_scene, 0, 0, application, str<Size>("PIKHOST"), 0);
    }
    if (FARPROC setParent = find("?setParent@CMC_ObjectsContainer", "QAEXPAV1"))
        ((void(__fastcall *)(void *, void *, void *))setParent)(g_scene, 0, application);
    int scene = getterOffset("?getScene@CMC_Object");
    trace("scene field", (void *)(size_t)scene);
    if (scene > 0) *(void **)((BYTE *)g_scene + scene) = g_scene;
}

// The legacy scene gets its object tables in CMC_Scene::initialize, together
// with units, cursors and music that all need a real window. Only the two
// tables are created here. Their offsets are per generation, and the CXString
// size tells the generations apart.
struct LegacySceneLayout { int stringSize; int objectList; int nameTable; };
static const LegacySceneLayout g_legacyLayouts[] = {
    { 12, 0xa8, 0xac },      // PIKLIB 7.1
    { 32, 0x158, 0x15c },    // PIKLIB 6.1
};

static void createLegacySceneTables(void *owner)
{
    const LegacySceneLayout *layout = 0;
    for (size_t i = 0; i < sizeof g_legacyLayouts / sizeof g_legacyLayouts[0]; ++i)
        if (g_legacyLayouts[i].stringSize == g_stringSize) layout = &g_legacyLayouts[i];
    if (!layout) {
        trace("no legacy scene layout for this CXString size");
        return;
    }
    BYTE *scene = (BYTE *)owner;
    void *names = alloc(0x100), *objects = alloc(0x100);
    ((void *(__fastcall *)(void *, void *, int, double, bool))require("??0CHashtable", "QAE@HN_N@Z"))(names, 0, 10001, 0.75, false);
    ((void *(__fastcall *)(void *, void *, int, float))require("??0CXVector", "QAE@HM@Z"))(objects, 0, 1001, 0.75f);
    *(void **)(scene + layout->nameTable) = names;
    *(void **)(scene + layout->objectList) = objects;
    trace("legacy name table", names);
}

// RANDOM is no declared type: the scene (from PIKLIB 8 the application) adds one
// plain object of that type when it initializes, which needs a window. In
// PIKLIB 6.1 every object holds its own runner, set there as well.
enum { RandomType = 102 };

template <int Size> static void addRandom()
{
    typedef void *(__fastcall * Ctor)(void *, void *, XStr<Size>, int);
    FARPROC add = find("?addObject@CMC_ObjectsContainer");
    if (!add) add = require("?addObject@CMC_Scene");
    void *object = alloc(0x100);
    FARPROC runnerCtor = find("??0CMC_Rand_Runner", "PAVCMC_Scene", "PAVCMC_Object");
    ((Ctor)require("??0CMC_Object", "VCXString", "H@Z"))(object, 0, str<Size>(runnerCtor ? "Random" : "RANDOM"), RandomType);
    if (runnerCtor) {
        void *runner = alloc(0x100);
        ((void *(__fastcall *)(void *, void *, void *, void *))runnerCtor)(runner, 0, g_scene, object);
        ((void(__fastcall *)(void *, void *, void *))require("?setRunner@CMC_Object"))(object, 0, runner);
    }
    ((void(__fastcall *)(void *, void *, void *))add)(g_scene, 0, object);
    trace("RANDOM", object);
}

static void bootstrap()
{
    if (!measureString()) {
        puts("ERR cannot measure CXString");
        ExitProcess(4);
    }
    trace("CXString size", (void *)(size_t)g_stringSize);
    trace("CXString text offset", (void *)(size_t)g_stringText);

    // toString is virtual; its slot is found by matching the exported
    // implementation against the exported CMC_Integer vtable.
    void **vtable = (void **)require("??_7CMC_Integer", "6B@");
    void *toString = (void *)require("?toString@CMC_Integer");
    for (int i = 0; i < 256 && g_toStringSlot < 0; ++i)
        if (vtable[i] == toString) g_toStringSlot = i;
    trace("toString slot", (void *)(size_t)g_toStringSlot);
    if (FARPROC init = find("?init@CMC_Condition", "UAEXXZ")) {
        void **conditionVtable = (void **)require("??_7CMC_Condition", "6B@");
        for (int i = 0; i < 256 && g_initSlot < 0; ++i)
            if (conditionVtable[i] == (void *)init) g_initSlot = i;
        trace("init slot", (void *)(size_t)g_initSlot);
    }

    // Global singletons the application normally creates at startup.
    callIfPresent("?initialize@CMC_RunnerFactory", "SAXXZ");
    if (FARPROC f = find("?initialize@CMC_VariableFactory", "SAXH@Z")) {
        trace("?initialize@CMC_VariableFactory(int)", f);
        ((void(__cdecl *)(int))f)(1000);
    }
    callIfPresent("?initialize@CMC_VariableFactory", "SAXXZ");
    callIfPresent("?initTrash@CMC_Behaviour", "SAXXZ");
    initHiResTimer();

    if (getenv("PIKHOST_WINDOW")) createWindow();
    g_scene = alloc(0x1000);
    if (FARPROC f = find("??0CMC_ObjectsContainer", "VCXString")) {
        BY_STRING_SIZE(createContainer, (f));
        locateCdPath();
        hookResolveFileName();
        hookBehaviourDestructor();
        hookTimer();
        if (g_cdPathGlobal && getenv("PIKHOST_CD")) setCdPath(g_cdPathGlobal);
    } else {
        g_legacy = true;
        if (g_window) constructScenes(); else constructScene(g_scene, 0, "PIKHOST");
        hookTimer();
    }
    if (g_window) setSceneUnit();
    BY_STRING_SIZE(addRandom, ());
    trace("scene ready", g_scene);
}

// From 7.2 on, objects finish construction in the virtual init, which a scene
// calls after resolveObjects (CMC_Condition, for one, builds its operand entries
// there). Only the objects that were there before the first init: a behaviour's
// init turns every inline {...} block into a behaviour of its own, already
// initialised, and a second init of those takes the engine down. CXVector keeps
// the count at +0x1c in every version; where the items live differs, so they
// are read through CXVector::at.
static void *containerObjects()
{
    return ((void *(__fastcall *)(void *, void *))require("?getObjects@CMC_ObjectsContainer", "QAEPAVCXVector"))(g_scene, 0);
}

static int objectCount()
{
    BYTE *objects = (BYTE *)containerObjects();
    return objects ? *(int *)(objects + 0x1c) : 0;
}

static void initObjects(int from)
{
    BYTE *objects = (BYTE *)containerObjects();
    if (!objects || g_initSlot < 0) return;
    typedef void *(__fastcall * At)(void *, void *, int);
    At at = (At)require("?at@CXVector", "QAEPAVCXObject");
    int count = *(int *)(objects + 0x1c);
    for (int i = from; i < count; ++i)
        if (void *object = at(objects, 0, i))
            ((void(__fastcall *)(void *, void *))((*(void ***)object)[g_initSlot]))(object, 0);
}

// Loads the file the way a scene loads its own: parse it into definition
// elements and let resolveObjects build them in passes by type (behaviours,
// then variables, conditions and expressions, graphics, input, groups ...),
// registering each object and, from 7.2 on, binding every BEHAVIOUR to its
// CONDITION afterwards.
//
// CMC_CNVLoader::load is not used: it resolves definitions one by one and never
// binds conditions, so RUNC there runs unconditionally. In PIKLIB 6.1 it is
// broken altogether (a CMC_Groupped built from a NULL definition element, and
// CMC_Scene::resolve turning every definition into a CMC_Behaviour).
//
// No window: objects would otherwise call into it. A few PIKLIB 8 builds (Robin
// Hood, Ksiega Dzungli, Angielski) read the window's language settings in
// CFile::Open and crash here instead.
template <int Size> static void loadElements(const char *path)
{
    typedef void *(__cdecl * LoadElements)(void *, XStr<Size>);
    typedef void *(__fastcall * ResolveObjects)(void *, void *, void *);
    void *elements = ((LoadElements)require("?load@CMElementsLoader", "PAVCWindow", "VCXString"))(g_window, str<Size>(path));
    trace("elements", elements);
    if (!elements) return;
    if (g_legacy) {
        ((ResolveObjects)require("?resolveObjects@CMC_Scene", "PAVCMElements"))(g_scene, 0, elements);
        // Here the scene initializes its objects itself, right before it starts.
        ((void(__fastcall *)(void *, void *))require("?onInit@CMC_Scene"))(g_scene, 0);
        return;
    }
    int before = objectCount();
    ((ResolveObjects)require("?resolveObjects@CMC_ObjectsContainer", "PAVCMElements"))(g_scene, 0, elements);
    initObjects(before);
}

static void commandLoad(const char *path)
{
    BY_STRING_SIZE(loadElements, (path));
    puts("OK");
}

template <int Size> static void runLine(const char *line, void **result)
{
    FARPROC run = require("?runLine@CMC_Behaviour", "SAPAVCMC_Variable");
    if (!g_legacy)
        *result = ((void *(__cdecl *)(void *, void *, XStr<Size>, void *))run)(g_scene, 0, str<Size>(line), 0);
    else
        *result = ((void *(__cdecl *)(void *, void *, XStr<Size>))run)(g_scene, 0, str<Size>(line));
}

// From 7.2 on, a line that ends in @BREAK or @ONEBREAK (also inside a behaviour
// it runs) returns -1 or -2 instead of an object, for its caller to stop at.
static bool isObject(void *result)
{
    return result && result != (void *)-1 && result != (void *)-2;
}

static void commandRun(const char *line)
{
    void *result;
    BY_STRING_SIZE(runLine, (line, &result));
    fputs("RES ", stdout);
    if (isObject(result)) putObject(result); else fputc('-', stdout);
    fputc('\n', stdout);
}

enum { ClassType = 3004 };   // CMC_Class: a CLASS and every instance of it

// "I|V": V among the instance's own objects. The container lookup would go on
// to its parent (the scene) for a name it lacks, so that link is cut for the
// call: a field the instance does not have reads as missing, not as the
// scene's object of the same name.
static void *getMember(void *container, const char *name)
{
    typedef int(__fastcall * GetType)(void *, void *);
    typedef void *(__fastcall * GetObject)(void *, void *, const char *);
    static GetType getType = (GetType)require("?getType@CMC_Object", "QAEHXZ");
    static int parent = getterOffset("?getParent@CMC_ObjectsContainer");
    FARPROC lookup = find("?getObject@CMC_ObjectsContainer", "PAD@Z");
    if (!container || !lookup || parent < 0 || getType(container, 0) != ClassType) return 0;
    void **link = (void **)((BYTE *)container + parent);
    void *saved = *link;
    *link = 0;
    void *object = ((GetObject)lookup)(container, 0, name);
    *link = saved;
    return object;
}

static void commandGet(char *name)
{
    char *next = strchr(name, '|');
    if (next) *next++ = 0;
    void *object = getObject(name);
    while (object && next) {
        char *part = next;
        next = strchr(part, '|');
        if (next) *next++ = 0;
        object = getMember(object, part);
    }
    fputs("VAL ", stdout);
    if (object) putObject(object); else fputc('-', stdout);
    fputc('\n', stdout);
}

static bool dispatch(char *line)
{
    g_commandStart = GetTickCount() | 1;
    __try {
        if (strncmp(line, "LOAD ", 5) == 0) commandLoad(line + 5);
        else if (strncmp(line, "RUN ", 4) == 0) commandRun(line + 4);
        else if (strncmp(line, "GET ", 4) == 0) commandGet(line + 4);
        else if (strncmp(line, "TICK ", 5) == 0) commandTick(line + 5);
        else if (strncmp(line, "MOUSE ", 6) == 0) commandMouse(line + 6);
        else if (strcmp(line, "QUIT") == 0) return false;
        else printf("ERR unknown command\n");
    } __except (reportCrash(GetExceptionInformation())) {
        ExitProcess(5);
    }
    fflush(stdout);
    g_commandStart = 0;
    return true;
}

int wmain(int argc, wchar_t **argv)
{
    if (argc != 2) {
        fputs("usage: pikhost <engine.dll>\n", stderr);
        return 2;
    }
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX | SEM_NOOPENFILEERRORBOX);
    g_lib = LoadLibraryW(argv[1]);
    if (!g_lib) {
        printf("ERR LoadLibrary failed: %lu\n", GetLastError());
        return 3;
    }
    HMODULE crt = GetModuleHandleA("MSVCR80.dll");      // BlooMoo
    if (!crt) crt = GetModuleHandleA("MSVCRT.dll");     // PIKLIB
    g_new = crt ? (void *(__cdecl *)(size_t))GetProcAddress(crt, "??2@YAPAXI@Z") : 0;
    if (!g_new) {
        puts("ERR engine CRT operator new not found");
        return 3;
    }
    // So a script error cannot block the run.
    hookImport(GetProcAddress(GetModuleHandleA("user32.dll"), "MessageBoxA"), captureMessageBoxA);
    hookImport(GetProcAddress(crt, "free"), keepBlock);
    hookImport(GetProcAddress(crt, "??3@YAXPAX@Z"), keepBlock);
    hookImport(GetProcAddress(GetModuleHandleA("kernel32.dll"), "GetTickCount"), virtualTickCount);
    g_trace = getenv("PIKHOST_TRACE") != 0;
    startWatchdog();

    g_commandStart = GetTickCount() | 1;
    __try {
        bootstrap();
    } __except (reportCrash(GetExceptionInformation())) {
        return 5;
    }
    g_commandStart = 0;
    printf("READY %s\n", g_legacy ? "legacy" : "modern");
    fflush(stdout);

    static char line[65536];
    while (fgets(line, sizeof line, stdin)) {
        size_t n = strlen(line);
        while (n && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
        if (!dispatch(line)) break;
    }
    return 0;
}
