// physhost - drives an original physics library directly, without the engine.
//
// Sekai.dll (the ODE wrapper behind the WORLD object) does not depend on
// PIKLIB/BlooMoo at all: it exports one class, ISekai, and imports only the
// CRT and three Win32 calls. This host loads it into a 32-bit process, makes
// one ISekai and lets the caller invoke its methods by name.
//
// Protocol: one command per stdin line, one reply line on stdout.
//
//   <Method> <args...>   call ISekai::<Method>. Arguments are the method's
//                        input parameters in order; pointer parameters are
//                        outputs and are not given. The overload is picked
//                        by the number of arguments. Names ignore case.
//                                    -> RES <hresult> [<out> ...] | ERR <why>
//   FRAME <ms> [<n>]     n game frames: advance the clock by ms, then
//                        MoveObjects, each time    -> OK <dt of the last one>
//                        Frames are numbered from 1 over the whole run.
//   CLOCK <ms>           advance the clock only                        -> OK
//   OBJECTS              every object of the world, in registry order
//                                    -> OBJ <id> <x> <y> <z> <active> <dynamic>
//                                       ... then END <count>
//   BODY <id>            the ODE rigid body of one object, BODIES of all
//                                    -> BODY <id> mass <m> inertia <9> pos <3>
//                                       quat <4> rot <9> lvel <3> avel <3>
//                                       force <3> torque <3>
//                                       ... then END <count> (BODIES)
//   JOINTS               every joint of the world that outlives a step (the
//                        contact joints do not), newest first
//                                    -> JOINT hinge <idA> <idB> anchor1 <3>
//                                       anchor2 <3> axis1 <3> axis2 <3> <motor>
//                                     | JOINT hinge2 <idA> <idB> anchor1 <3>
//                                       anchor2 <3> axis1 <3> axis2 <3> <motor>
//                                       <motor> susperp <e> suspcfm <c>
//                                     | JOINT type<n> <idA> <idB>
//                                       ... then END <count>
//                        Anchors and axes are in the frame of their own body.
//                        <motor> is: vel <v> fmax <f> lostop <l> histop <h>
//                        fudge <f> cfm <c> stoperp <e> stopcfm <c> bounce <b>
//                        (stops in radians). Id -1 is the static world.
//   WORLD                -> WORLD bodies <n> joints <n> gravity <3> erp <e>
//                           cfm <c>
//   CONTACTS             every contact joint made during the last FRAME
//                                    -> CON <frame> <idA> <idB> pos <3>
//                                       normal <3> depth <d> mu <mu>
//                                       bounce <b> bouncevel <v> cfm <c>
//                                       ... then END <count>
//   WORDS <id> [<n>]     the Sekai object as n hex dwords (layout work)
//   DOUBLES <id> <offset> [<n>]
//                        n doubles behind the pointer at <offset> of the
//                        Sekai object, e.g. its ODE body (layout work)
//   SIGS                 the callable methods and their parameter types
//   QUIT
//
// "MSG <text>" is printed for a message box the library tries to show. A crash
// inside the library is reported as "CRASH <code> <rva>" and ends the process.
//
// Axes: OBJECTS and the ISekai methods speak Sekai's coordinates. BODY and
// CONTACTS print ODE's own numbers untouched, and Sekai swaps the last two
// axes on the way: Sekai (x, y, z) is ODE (x, z, y), so gravity pulls along
// ODE -z. Matrices are row by row. force and torque are the accumulators, which
// a step clears, so they show what was added since the last FRAME.
//
// Time: Sekai measures the frame itself (QueryPerformanceCounter, or
// timeGetTime without it) inside MoveObjects; ISekai::Step is an empty stub.
// Both clocks are replaced by one virtual clock that only FRAME and CLOCK
// move, so a run is repeatable. MoveObjects still smooths the step against
// its running average and the world caps it at 30 ms, as in the game.
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static HMODULE g_lib;
static void *g_sekai;                   // the ISekai: one pointer to its implementation

// ------------------------------------------------------------------ clock

static LONGLONG g_micros = 1000000;     // never 0: Sekai reads 0 as "no stamp yet"

static BOOL WINAPI virtualCounter(LARGE_INTEGER *value) { value->QuadPart = g_micros; return TRUE; }
static BOOL WINAPI virtualFrequency(LARGE_INTEGER *value) { value->QuadPart = 1000000; return TRUE; }
static DWORD WINAPI virtualTime() { return (DWORD)(g_micros / 1000); }

static int WINAPI captureMessageBoxA(HWND, LPCSTR text, LPCSTR, UINT)
{
    printf("MSG %s\n", text ? text : "");
    fflush(stdout);
    return IDOK;
}

static void hookImport(const char *module, const char *name, void *replacement)
{
    HMODULE owner = GetModuleHandleA(module);
    FARPROC original = owner ? GetProcAddress(owner, name) : 0;
    if (!original) return;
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

// ---------------------------------------------------------------- methods

// The exports are C++ names, so each one carries its own signature:
// "?GetPosition@ISekai@@QAEJKPAM00@Z" is long GetPosition(ulong, float *,
// float *, float *). That is enough to call any of them without declaring it.
enum Kind { Ulong, Int, Float, Double, Bool, Text, OutFloat, OutBool, OutUlong, OutPointer };
enum { MaxParams = 16, MaxMethods = 128 };

struct Method {
    const char *name;       // points into the export table
    int nameLength;
    void *address;
    Kind params[MaxParams];
    int count, inputs;
};
static Method g_methods[MaxMethods];
static int g_methodCount;

static bool isOutput(Kind kind) { return kind >= OutFloat; }

// One parameter type at `p`; returns its length, 0 for one this host does not know.
static int parseType(const char *p, Kind *kind)
{
    switch (*p) {
    case 'K': *kind = Ulong; return 1;
    case 'H': case 'J': *kind = Int; return 1;
    case 'M': *kind = Float; return 1;
    case 'N': *kind = Double; return 1;
    }
    if (!strncmp(p, "_N", 2)) { *kind = Bool; return 2; }
    if (!strncmp(p, "PBD", 3)) { *kind = Text; return 3; }
    if (!strncmp(p, "PAM", 3)) { *kind = OutFloat; return 3; }
    if (!strncmp(p, "PA_N", 4)) { *kind = OutBool; return 4; }
    if (!strncmp(p, "PAK", 3)) { *kind = OutUlong; return 3; }
    if (!strncmp(p, "PAPAV", 5)) {          // a class pointer, up to the "@@" that closes its name
        const char *end = strstr(p, "@@");
        if (!end) return 0;
        *kind = OutPointer;
        return (int)(end - p) + 2;
    }
    return 0;
}

static bool parseSignature(const char *p, Method *m)
{
    Kind seen[10];          // a digit repeats an earlier type that took more than one character
    int seenCount = 0;
    m->count = m->inputs = 0;
    if (!strcmp(p, "XZ")) return true;      // (void)
    while (*p && *p != '@') {
        Kind kind;
        if (*p >= '0' && *p <= '9') {
            if (*p - '0' >= seenCount) return false;
            kind = seen[*p - '0'];
            ++p;
        } else {
            int length = parseType(p, &kind);
            if (!length) return false;
            if (length > 1 && seenCount < 10) seen[seenCount++] = kind;
            p += length;
        }
        if (m->count == MaxParams) return false;
        m->params[m->count++] = kind;
        if (!isOutput(kind)) ++m->inputs;
    }
    return true;
}

static void collectMethods()
{
    static const char marker[] = "@ISekai@@QAEJ";       // public: long __thiscall ISekai::
    BYTE *base = (BYTE *)g_lib;
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + ((IMAGE_DOS_HEADER *)base)->e_lfanew);
    IMAGE_DATA_DIRECTORY dir = nt->OptionalHeader.DataDirectory[IMAGE_DIRECTORY_ENTRY_EXPORT];
    if (!dir.VirtualAddress) return;
    IMAGE_EXPORT_DIRECTORY *exports = (IMAGE_EXPORT_DIRECTORY *)(base + dir.VirtualAddress);
    DWORD *names = (DWORD *)(base + exports->AddressOfNames);
    for (DWORD i = 0; i < exports->NumberOfNames && g_methodCount < MaxMethods; ++i) {
        const char *name = (const char *)(base + names[i]);
        const char *at = strstr(name, marker);
        if (name[0] != '?' || name[1] == '?' || !at) continue;
        Method *m = &g_methods[g_methodCount];
        m->name = name + 1;
        m->nameLength = (int)(at - name) - 1;
        m->address = (void *)GetProcAddress(g_lib, name);
        if (m->address && parseSignature(at + sizeof marker - 1, m)) ++g_methodCount;
        else fprintf(stderr, "physhost: skipped %s\n", name);
    }
}

// __thiscall with the argument words already laid out as they go on the stack.
static DWORD invoke(void *function, void *self, DWORD *words, int count)
{
    DWORD result;
    __asm {
        mov ecx, count
        mov esi, words
    next:
        test ecx, ecx
        jz ready
        dec ecx
        push dword ptr [esi + ecx * 4]
        jmp next
    ready:
        mov ecx, self
        call function
        mov result, eax
    }
    return result;
}

static const char *kindName(Kind kind)
{
    static const char *names[] = { "ulong", "int", "float", "double", "bool", "text",
                                   "->float", "->bool", "->ulong", "->pointer" };
    return names[kind];
}

static void commandSigs()
{
    for (int i = 0; i < g_methodCount; ++i) {
        Method *m = &g_methods[i];
        printf("SIG %.*s", m->nameLength, m->name);
        for (int p = 0; p < m->count; ++p) printf(" %s", kindName(m->params[p]));
        putchar('\n');
    }
    printf("END %d\n", g_methodCount);
}

static bool parseBool(const char *text)
{
    return !_stricmp(text, "true") || atoi(text) != 0;
}

// False when the line names no method at all, so the caller can report it.
static bool commandCall(char *line)
{
    char *tokens[MaxParams + 1];
    int count = 0;
    for (char *token = strtok(line, " \t"); token && count <= MaxParams; token = strtok(0, " \t"))
        tokens[count++] = token;
    if (!count) return false;
    Method *method = 0;
    bool known = false;
    for (int i = 0; i < g_methodCount && !method; ++i) {
        Method *m = &g_methods[i];
        if ((int)strlen(tokens[0]) != m->nameLength || _strnicmp(tokens[0], m->name, m->nameLength)) continue;
        known = true;
        if (m->inputs == count - 1) method = m;
    }
    if (!known) return false;
    if (!method) {
        puts("ERR wrong number of arguments (see SIGS)");
        return true;
    }

    DWORD words[MaxParams * 2];
    DWORD outputs[MaxParams];
    int used = 0, next = 1;
    for (int p = 0; p < method->count; ++p) {
        Kind kind = method->params[p];
        if (isOutput(kind)) {
            outputs[p] = 0;
            words[used++] = (DWORD)&outputs[p];
            continue;
        }
        const char *text = tokens[next++];
        switch (kind) {
        case Ulong: words[used++] = strtoul(text, 0, 0); break;
        case Int: words[used++] = (DWORD)strtol(text, 0, 0); break;
        case Bool: words[used++] = parseBool(text); break;
        case Text: words[used++] = (DWORD)text; break;
        case Float: { float value = (float)atof(text); memcpy(&words[used++], &value, 4); break; }
        case Double: { double value = atof(text); memcpy(&words[used], &value, 8); used += 2; break; }
        default: break;
        }
    }
    DWORD result = invoke(method->address, g_sekai, words, used);
    printf("RES %08lx", result);
    for (int p = 0; p < method->count; ++p) {
        switch (method->params[p]) {
        case OutFloat: { float value; memcpy(&value, &outputs[p], 4); printf(" %.9g", value); break; }
        case OutBool: printf(" %d", (int)(BYTE)outputs[p]); break;
        case OutUlong: printf(" %lu", outputs[p]); break;
        case OutPointer: printf(" %08lx", outputs[p]); break;
        default: break;
        }
    }
    putchar('\n');
    return true;
}

// ------------------------------------------------------------------ clock

static int g_contactCount, g_contactsDropped, g_frame;

static void advance(const char *ms)
{
    g_micros += (LONGLONG)(atof(ms) * 1000.0 + 0.5);
}

static void commandFrame(char *arguments)
{
    char *ms = strtok(arguments, " \t");
    char *times = strtok(0, " \t");
    if (!ms) {
        puts("ERR usage: FRAME <ms> [<n>]");
        return;
    }
    Method *move = 0;
    for (int i = 0; i < g_methodCount; ++i)
        if (g_methods[i].nameLength == 11 && !strncmp(g_methods[i].name, "MoveObjects", 11)) move = &g_methods[i];
    if (!move) {
        puts("ERR no MoveObjects");
        return;
    }
    float dt = 0;       // left alone by MoveObjects when the timer is stopped
    g_contactCount = g_contactsDropped = 0;
    for (int n = times ? atoi(times) : 1; n > 0; --n) {
        advance(ms);
        ++g_frame;
        DWORD word = (DWORD)&dt;
        invoke(move->address, g_sekai, &word, 1);
    }
    printf("OK %.9g\n", dt);
}

// ------------------------------------------------------------------ state

// Where this build keeps its objects. Sekai exports no way to list them, so the
// registry is read from the image: a pointer to { ..., int count @8, object **
// items @0xc }. Offsets inside an object are the ones the Frida tracer
// (tools/riwc_physics_trace_frida.js) was verified with.
//
// ODE is linked in statically (double precision, the 0.5 dxBody) and exports
// nothing, so its two functions the host needs are RVAs as well.
struct Layout {
    DWORD timeDateStamp, sizeOfImage;
    DWORD registry;                         // RVA of the registry pointer
    int id, active, body, geom, x;          // offsets in a Sekai object
    DWORD createContact;                    // RVA of dJointCreateContact
    BYTE createContactPrologue[8];          // its first whole instructions
    DWORD geomGetBody;                      // RVA of dGeomGetBody
};
static const Layout g_layouts[] = {
    // Reksio i Wehikul Czasu (sha1 d0fe69735317)
    { 0x417f9ff0, 0x45000, 0x40624, 0x08, 0x18, 0x1c, 0x20, 0x68,
      0xd560, { 0x53, 0x55, 0x56, 0x57, 0x8b, 0x7c, 0x24, 0x14 }, 0xc8b0 },
};
static const Layout *g_layout;

static void identifyBuild(DWORD *stamp, DWORD *size)
{
    BYTE *base = (BYTE *)g_lib;
    IMAGE_NT_HEADERS *nt = (IMAGE_NT_HEADERS *)(base + ((IMAGE_DOS_HEADER *)base)->e_lfanew);
    *stamp = nt->FileHeader.TimeDateStamp;
    *size = nt->OptionalHeader.SizeOfImage;
    for (size_t i = 0; i < sizeof g_layouts / sizeof g_layouts[0]; ++i)
        if (g_layouts[i].timeDateStamp == *stamp && g_layouts[i].sizeOfImage == *size) g_layout = &g_layouts[i];
}

static int objectCount(BYTE ***items)
{
    if (!g_layout) return -1;
    BYTE *registry = *(BYTE **)((BYTE *)g_lib + g_layout->registry);
    if (!registry) return 0;
    *items = *(BYTE ***)(registry + 0xc);
    return *(int *)(registry + 8);
}

static BYTE *findObject(const char *id)
{
    BYTE **items = 0;
    int count = objectCount(&items), wanted = atoi(id);
    for (int i = 0; i < count; ++i)
        if (items[i] && *(int *)(items[i] + g_layout->id) == wanted) return items[i];
    return 0;
}

static void commandObjects()
{
    BYTE **items = 0;
    int count = objectCount(&items);
    if (count < 0) {
        puts("ERR object layout of this Sekai build is not known");
        return;
    }
    for (int i = 0; i < count; ++i) {
        BYTE *object = items[i];
        if (!object) continue;
        float *position = (float *)(object + g_layout->x);
        printf("OBJ %d %.9g %.9g %.9g %d %d\n", *(int *)(object + g_layout->id),
               position[0], position[1], position[2],
               (int)object[g_layout->active], *(void **)(object + g_layout->body) != 0);
    }
    printf("END %d\n", count);
}

// dxBody of ODE 0.5 built with dDOUBLE; vectors are 4 doubles, matrices 3x4.
enum { BodyMass = 0x20, BodyInertia = 0x48, BodyPosition = 0x110, BodyQuaternion = 0x130,
       BodyRotation = 0x150, BodyLinearVel = 0x1b0, BodyAngularVel = 0x1d0,
       BodyForce = 0x1f0, BodyTorque = 0x210 };

static void putDoubles(const char *label, const BYTE *from, int count)
{
    printf(" %s", label);
    for (int i = 0; i < count; ++i) printf(" %.17g", *(const double *)(from + i * 8));
}

static void putMatrix(const char *label, const BYTE *from)
{
    printf(" %s", label);
    for (int row = 0; row < 3; ++row)
        for (int column = 0; column < 3; ++column) printf(" %.17g", *(const double *)(from + (row * 4 + column) * 8));
}

static bool putBody(BYTE *object)
{
    BYTE *body = *(BYTE **)(object + g_layout->body);
    if (!body) return false;
    printf("BODY %d", *(int *)(object + g_layout->id));
    putDoubles("mass", body + BodyMass, 1);
    putMatrix("inertia", body + BodyInertia);
    putDoubles("pos", body + BodyPosition, 3);
    putDoubles("quat", body + BodyQuaternion, 4);
    putMatrix("rot", body + BodyRotation);
    putDoubles("lvel", body + BodyLinearVel, 3);
    putDoubles("avel", body + BodyAngularVel, 3);
    putDoubles("force", body + BodyForce, 3);
    putDoubles("torque", body + BodyTorque, 3);
    putchar('\n');
    return true;
}

static void commandBody(const char *id)
{
    BYTE *object = findObject(id);
    if (!object) puts(g_layout ? "ERR no such object" : "ERR object layout of this Sekai build is not known");
    else if (!putBody(object)) puts("ERR the object has no body (static)");
}

static void commandBodies()
{
    BYTE **items = 0;
    int count = objectCount(&items), bodies = 0;
    if (count < 0) {
        puts("ERR object layout of this Sekai build is not known");
        return;
    }
    for (int i = 0; i < count; ++i)
        if (items[i] && putBody(items[i])) ++bodies;
    printf("END %d\n", bodies);
}

// ----------------------------------------------------------------- joints

// dxWorld and dxJoint of the same ODE. Every dObject starts with { world, next,
// tome, userdata, tag }; a joint goes on with { vtable, flags, node[2] { joint,
// body, next }, feedback } and its own data at 0x38. The vtable is { size,
// init, getInfo1, getInfo2, typenum }.
enum { ObjectWorld = 0x00, ObjectNext = 0x04,
       WorldFirstJoint = 0x04, WorldBodyCount = 0x08, WorldJointCount = 0x0c, WorldGravity = 0x10,
       WorldErp = 0x30, WorldCfm = 0x38,
       JointVtable = 0x14, JointBody1 = 0x20, JointBody2 = 0x2c, JointData = 0x38, VtableType = 0x10,
       MotorSize = 0x58, TypeHinge = 2, TypeHinge2 = 6 };

static BYTE *findWorld()
{
    BYTE **items = 0;
    int count = objectCount(&items);
    for (int i = 0; i < count; ++i) {
        BYTE *body = items[i] ? *(BYTE **)(items[i] + g_layout->body) : 0;
        if (body) return *(BYTE **)(body + ObjectWorld);
    }
    return 0;
}

static int bodyOwner(void *body)
{
    BYTE **items = 0;
    int count = objectCount(&items);
    for (int i = 0; body && i < count; ++i)
        if (items[i] && *(void **)(items[i] + g_layout->body) == body) return *(int *)(items[i] + g_layout->id);
    return -1;
}

static void putMotor(const BYTE *motor)
{
    static const char *const names[] = { "vel", "fmax", "lostop", "histop", "fudge", "cfm", "stoperp", "stopcfm", "bounce" };
    for (int i = 0; i < 9; ++i) putDoubles(names[i], motor + i * 8, 1);
}

static void commandJoints()
{
    BYTE *world = g_layout ? findWorld() : 0;
    if (!world) {
        puts(g_layout ? "ERR no body to find the world by" : "ERR object layout of this Sekai build is not known");
        return;
    }
    int count = 0;
    for (BYTE *joint = *(BYTE **)(world + WorldFirstJoint); joint && !IsBadReadPtr(joint, JointData);
         joint = *(BYTE **)(joint + ObjectNext), ++count) {
        int type = *(int *)(*(BYTE **)(joint + JointVtable) + VtableType);
        int first = bodyOwner(*(void **)(joint + JointBody1)), second = bodyOwner(*(void **)(joint + JointBody2));
        const BYTE *data = joint + JointData;
        if (type != TypeHinge && type != TypeHinge2) {
            printf("JOINT type%d %d %d\n", type, first, second);
            continue;
        }
        printf("JOINT %s %d %d", type == TypeHinge ? "hinge" : "hinge2", first, second);
        putDoubles("anchor1", data, 3);
        putDoubles("anchor2", data + 0x20, 3);
        putDoubles("axis1", data + 0x40, 3);
        putDoubles("axis2", data + 0x60, 3);
        if (type == TypeHinge) {
            putMotor(data + 0xa0);              // after qrel
        } else {
            putMotor(data + 0xd0);              // after c0, s0, v1, v2
            putMotor(data + 0xd0 + MotorSize);
            putDoubles("susperp", data + 0xd0 + 2 * MotorSize, 1);
            putDoubles("suspcfm", data + 0xd8 + 2 * MotorSize, 1);
        }
        putchar('\n');
    }
    printf("END %d\n", count);
}

static void commandWorld()
{
    BYTE *world = g_layout ? findWorld() : 0;
    if (!world) {
        puts(g_layout ? "ERR no body to find the world by" : "ERR object layout of this Sekai build is not known");
        return;
    }
    printf("WORLD bodies %d joints %d", *(int *)(world + WorldBodyCount), *(int *)(world + WorldJointCount));
    putDoubles("gravity", world + WorldGravity, 3);
    putDoubles("erp", world + WorldErp, 1);
    putDoubles("cfm", world + WorldCfm, 1);
    putchar('\n');
}

// --------------------------------------------------------------- contacts

// Sekai's collision callback turns every contact point into a contact joint
// through dJointCreateContact(world, group, const dContact *). That call is
// detoured and the dContact copied: surface { int mode; double mu, mu2, bounce,
// bounce_vel, soft_erp, soft_cfm, ... } then, at 0x58, geom { pos[4], normal[4],
// depth, g1, g2 }.
enum { ContactMu = 0x08, ContactBounce = 0x18, ContactBounceVel = 0x20, ContactCfm = 0x30,
       ContactPosition = 0x58, ContactNormal = 0x78, ContactDepth = 0x98, ContactGeom1 = 0xa0,
       ContactGeom2 = 0xa4, ContactSize = 200, MaxContacts = 8192 };

struct Contact {
    int frame, first, second;
    BYTE data[ContactSize];
};
static Contact g_contacts[MaxContacts];
static void *(__cdecl *g_createContact)(void *, void *, const BYTE *);

// The object a geom belongs to: by its body, or by the geom itself when it has none.
static int geomOwner(void *geom)
{
    void *body = ((void *(__cdecl *)(void *))((BYTE *)g_lib + g_layout->geomGetBody))(geom);
    BYTE **items = 0;
    int count = objectCount(&items);
    for (int i = 0; i < count; ++i) {
        if (!items[i]) continue;
        void *own = body ? *(void **)(items[i] + g_layout->body) : *(void **)(items[i] + g_layout->geom);
        if (own == (body ? body : geom)) return *(int *)(items[i] + g_layout->id);
    }
    return -1;
}

static void *__cdecl contactShim(void *world, void *group, const BYTE *contact)
{
    if (g_contactCount < MaxContacts) {
        Contact *c = &g_contacts[g_contactCount++];
        c->frame = g_frame;
        c->first = geomOwner(*(void **)(contact + ContactGeom1));
        c->second = geomOwner(*(void **)(contact + ContactGeom2));
        memcpy(c->data, contact, ContactSize);
    } else {
        ++g_contactsDropped;
    }
    return g_createContact(world, group, contact);
}

static void hookContacts()
{
    if (!g_layout) return;
    BYTE *code = (BYTE *)g_lib + g_layout->createContact;
    const int length = sizeof g_layout->createContactPrologue;
    if (memcmp(code, g_layout->createContactPrologue, length)) return;
    BYTE *trampoline = (BYTE *)VirtualAlloc(0, 16, MEM_COMMIT | MEM_RESERVE, PAGE_EXECUTE_READWRITE);
    memcpy(trampoline, code, length);
    trampoline[length] = 0xE9;
    *(int *)(trampoline + length + 1) = (int)(code + length) - (int)(trampoline + length + 5);
    DWORD old;
    VirtualProtect(code, 5, PAGE_EXECUTE_READWRITE, &old);
    code[0] = 0xE9;
    *(int *)(code + 1) = (int)(BYTE *)contactShim - (int)(code + 5);
    VirtualProtect(code, 5, old, &old);
    FlushInstructionCache(GetCurrentProcess(), code, 5);
    g_createContact = (void *(__cdecl *)(void *, void *, const BYTE *))trampoline;
}

static void commandContacts()
{
    if (!g_createContact) {
        puts("ERR contacts of this Sekai build cannot be read");
        return;
    }
    for (int i = 0; i < g_contactCount; ++i) {
        Contact *c = &g_contacts[i];
        printf("CON %d %d %d", c->frame, c->first, c->second);
        putDoubles("pos", c->data + ContactPosition, 3);
        putDoubles("normal", c->data + ContactNormal, 3);
        putDoubles("depth", c->data + ContactDepth, 1);
        putDoubles("mu", c->data + ContactMu, 1);
        putDoubles("bounce", c->data + ContactBounce, 1);
        putDoubles("bouncevel", c->data + ContactBounceVel, 1);
        putDoubles("cfm", c->data + ContactCfm, 1);
        putchar('\n');
    }
    if (g_contactsDropped) printf("END %d +%d dropped\n", g_contactCount, g_contactsDropped);
    else printf("END %d\n", g_contactCount);
}

static void commandWords(char *arguments)
{
    char *id = strtok(arguments, " \t");
    char *countText = strtok(0, " \t");
    BYTE *object = id ? findObject(id) : 0;
    if (!object) {
        puts("ERR no such object");
        return;
    }
    int count = countText ? atoi(countText) : 64;
    fputs("WORDS", stdout);
    for (int i = 0; i < count && !IsBadReadPtr(object + i * 4, 4); ++i) printf(" %08lx", *(DWORD *)(object + i * 4));
    putchar('\n');
}

static void commandDoubles(char *arguments)
{
    char *id = strtok(arguments, " \t");
    char *offset = strtok(0, " \t");
    char *countText = strtok(0, " \t");
    BYTE *object = id ? findObject(id) : 0;
    if (!object || !offset) {
        puts(object ? "ERR usage: DOUBLES <id> <offset> [<n>]" : "ERR no such object");
        return;
    }
    BYTE *target = *(BYTE **)(object + strtoul(offset, 0, 0));
    int count = countText ? atoi(countText) : 64;
    if (!target || IsBadReadPtr(target, count * 8)) {
        puts("ERR no readable block behind that pointer");
        return;
    }
    fputs("DOUBLES", stdout);
    for (int i = 0; i < count; ++i) printf(" %.17g", *(double *)(target + i * 8));
    putchar('\n');
}

// --------------------------------------------------------------- commands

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

static bool dispatch(char *line)
{
    __try {
        if (!strcmp(line, "QUIT")) return false;
        else if (!strncmp(line, "FRAME ", 6)) commandFrame(line + 6);
        else if (!strncmp(line, "CLOCK ", 6)) { advance(line + 6); puts("OK"); }
        else if (!strcmp(line, "OBJECTS")) commandObjects();
        else if (!strncmp(line, "BODY ", 5)) commandBody(line + 5);
        else if (!strcmp(line, "BODIES")) commandBodies();
        else if (!strcmp(line, "CONTACTS")) commandContacts();
        else if (!strcmp(line, "JOINTS")) commandJoints();
        else if (!strcmp(line, "WORLD")) commandWorld();
        else if (!strncmp(line, "WORDS ", 6)) commandWords(line + 6);
        else if (!strncmp(line, "DOUBLES ", 8)) commandDoubles(line + 8);
        else if (!strcmp(line, "SIGS")) commandSigs();
        else if (!commandCall(line)) puts("ERR unknown command");
    } __except (reportCrash(GetExceptionInformation())) {
        ExitProcess(5);
    }
    fflush(stdout);
    return true;
}

static bool createSekai()
{
    FARPROC constructor = GetProcAddress(g_lib, "??0ISekai@@QAE@XZ");
    if (!constructor) return false;
    g_sekai = calloc(1, 64);
    invoke((void *)constructor, g_sekai, 0, 0);
    return *(void **)g_sekai != 0;
}

int wmain(int argc, wchar_t **argv)
{
    if (argc != 2) {
        fputs("usage: physhost <Sekai.dll>\n", stderr);
        return 2;
    }
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX | SEM_NOOPENFILEERRORBOX);
    g_lib = LoadLibraryW(argv[1]);
    if (!g_lib) {
        printf("ERR LoadLibrary failed: %lu\n", GetLastError());
        return 3;
    }
    hookImport("kernel32.dll", "QueryPerformanceCounter", virtualCounter);
    hookImport("kernel32.dll", "QueryPerformanceFrequency", virtualFrequency);
    LoadLibraryA("winmm.dll");
    hookImport("winmm.dll", "timeGetTime", virtualTime);
    hookImport("user32.dll", "MessageBoxA", captureMessageBoxA);

    DWORD stamp, size;
    identifyBuild(&stamp, &size);
    hookContacts();
    collectMethods();
    bool created = false;
    __try {
        created = createSekai();
    } __except (reportCrash(GetExceptionInformation())) {
        return 5;
    }
    if (!created) {
        puts("ERR not a Sekai library (no ISekai)");
        return 3;
    }
    printf("READY sekai %08lx %08lx %s\n", stamp, size, g_layout ? "layout" : "nolayout");
    fflush(stdout);

    static char line[4096];
    while (fgets(line, sizeof line, stdin)) {
        size_t n = strlen(line);
        while (n && (line[n - 1] == '\n' || line[n - 1] == '\r')) line[--n] = 0;
        if (!dispatch(line)) break;
    }
    return 0;
}
