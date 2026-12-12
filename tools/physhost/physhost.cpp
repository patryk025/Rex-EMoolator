// physhost - drives an original physics library directly, without the engine.
//
//   physhost <library.dll>
//
// The library is loaded into this 32-bit process and handed to the module that
// knows it, picked by what the library exports:
//
//   sekai.cpp    Sekai.dll, the ODE wrapper behind the WORLD object
//   newton.cpp   Newton.dll, Newton Game Dynamics behind the INERTIA object
//
// Protocol: one command per stdin line, replies on stdout. The first line is
// "READY <module> ..." (or "ERR <why>" and the process ends). The commands are
// the module's own and are described at the top of its file; QUIT ends any
// session. A crash inside the library is reported as "CRASH <code> <rva>" and
// ends the process with exit code 5.
#include "host.h"

HMODULE g_lib;

static const Module *const g_modules[] = { &g_sekaiModule, &g_newtonModule };
static const Module *g_module;

static int reportCrash(EXCEPTION_POINTERS *e)
{
    BYTE *base = (BYTE *)g_lib;
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + ((IMAGE_DOS_HEADER *)base)->e_lfanew);
    DWORD ip = e->ContextRecord->Eip, start = (DWORD)base;
    bool inside = ip >= start && ip < start + nt->OptionalHeader.SizeOfImage;
    printf("CRASH %08lx %08lx\n", e->ExceptionRecord->ExceptionCode, inside ? ip - start : ip);
    fflush(stdout);
    return EXCEPTION_EXECUTE_HANDLER;
}

// The module calls into the library, so both of its entry points run guarded.
static bool guarded(char *line)
{
    bool ok = true;
    __try {
        if (line) g_module->run(line);
        else ok = g_module->start();
    } __except (reportCrash(GetExceptionInformation())) {
        ExitProcess(5);
    }
    fflush(stdout);
    return ok;
}

int wmain(int argc, wchar_t **argv)
{
    if (argc != 2) {
        fputs("usage: physhost <Sekai.dll | Newton.dll>\n", stderr);
        return 2;
    }
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX | SEM_NOOPENFILEERRORBOX);
    g_lib = LoadLibraryW(argv[1]);
    if (!g_lib) {
        printf("ERR LoadLibrary failed: %lu\n", GetLastError());
        return 3;
    }
    for (size_t i = 0; i < sizeof g_modules / sizeof g_modules[0] && !g_module; ++i)
        if (g_modules[i]->accepts()) g_module = g_modules[i];
    if (!g_module) {
        puts("ERR no module knows this library (neither ISekai nor NewtonCreate is exported)");
        return 3;
    }
    if (!guarded(0)) return 3;

    static char line[16384];
    while (fgets(line, sizeof line, stdin)) {
        size_t n = strlen(line);
        while (n && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
        if (!strcmp(line, "QUIT")) break;
        guarded(line);
    }
    return 0;
}
