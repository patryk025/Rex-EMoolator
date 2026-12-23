// Stand-ins for DirectDraw, DirectSound, DirectInput and the Windows timers, for a scene with a window.
//
// The engines create their devices full screen: with the real DirectDraw every run would
// switch the display mode, and sound would follow the real clock. These keep everything in
// memory and move only with g_now, the clock of TICK, so a run is repeatable and several
// can go at once. They cover what the engines call; every other method returns success.
//
// A COM object is a pointer to a table of __stdcall functions with a known number of
// arguments, so the tables are built from generic stubs, and only some entries are real.
#include <mmsystem.h>
#include <ddraw.h>
#include <dsound.h>

static DWORD g_now = 0x00100000;

template <int N> struct Stub;
template <> struct Stub<0> { static HRESULT __stdcall ok(void *) { return 0; } };
template <> struct Stub<1> { static HRESULT __stdcall ok(void *, int) { return 0; } };
template <> struct Stub<2> { static HRESULT __stdcall ok(void *, int, int) { return 0; } };
template <> struct Stub<3> { static HRESULT __stdcall ok(void *, int, int, int) { return 0; } };
template <> struct Stub<4> { static HRESULT __stdcall ok(void *, int, int, int, int) { return 0; } };
template <> struct Stub<5> { static HRESULT __stdcall ok(void *, int, int, int, int, int) { return 0; } };
template <> struct Stub<7> { static HRESULT __stdcall ok(void *, int, int, int, int, int, int, int) { return 0; } };

// "arguments" has one digit per method: its argument count without `this`.
static void fillTable(void **table, const char *arguments)
{
    static void *const stubs[] = { Stub<0>::ok, Stub<1>::ok, Stub<2>::ok, Stub<3>::ok, Stub<4>::ok, Stub<5>::ok, 0, Stub<7>::ok };
    for (int i = 0; arguments[i]; ++i) table[i] = stubs[arguments[i] - '0'];
}

static ULONG __stdcall comReference(void *) { return 1; }      // AddRef and Release: nothing is freed

static HRESULT __stdcall comSame(void *self, REFIID, void **out)
{
    *out = self;
    return 0;
}

static void *zeroed(size_t size) { return VirtualAlloc(0, size, MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE); }

// ---------------------------------------------------------------- DirectDraw

enum { ScreenWidth = 800, ScreenHeight = 600 };

struct FakeSurface {
    void **table;
    DWORD width, height, caps;
    BYTE *pixels;
    FakeSurface *back;
};

static void *g_surfaceTable[49], *g_drawTable[30], *g_clipperTable[9];
static void **g_clipper = g_clipperTable;

static void describeFormat(DDPIXELFORMAT *format)
{
    memset(format, 0, sizeof *format);
    format->dwSize = sizeof *format;
    format->dwFlags = DDPF_RGB;
    format->dwRGBBitCount = 16;
    format->dwRBitMask = 0xF800;
    format->dwGBitMask = 0x07E0;
    format->dwBBitMask = 0x001F;
}

static HRESULT __stdcall surfaceDescribe(FakeSurface *surface, DDSURFACEDESC2 *desc)
{
    memset(desc, 0, sizeof *desc);
    desc->dwSize = sizeof *desc;
    desc->dwFlags = DDSD_CAPS | DDSD_WIDTH | DDSD_HEIGHT | DDSD_PITCH | DDSD_LPSURFACE | DDSD_PIXELFORMAT;
    desc->dwWidth = surface->width;
    desc->dwHeight = surface->height;
    desc->lPitch = surface->width * 2;
    desc->lpSurface = surface->pixels;
    desc->ddsCaps.dwCaps = surface->caps;
    describeFormat(&desc->ddpfPixelFormat);
    return 0;
}

static HRESULT __stdcall surfaceFormat(FakeSurface *, DDPIXELFORMAT *format)
{
    describeFormat(format);
    return 0;
}

static HRESULT __stdcall surfaceLock(FakeSurface *surface, RECT *area, DDSURFACEDESC2 *desc, DWORD, HANDLE)
{
    surfaceDescribe(surface, desc);
    if (area) desc->lpSurface = surface->pixels + area->top * desc->lPitch + area->left * 2;
    return 0;
}

static FakeSurface *createSurface(DWORD width, DWORD height, DWORD caps)
{
    FakeSurface *surface = (FakeSurface *)zeroed(sizeof(FakeSurface));
    surface->table = g_surfaceTable;
    surface->width = width;
    surface->height = height;
    surface->caps = caps;
    surface->pixels = (BYTE *)zeroed((width + 4) * (height + 4) * 2);
    return surface;
}

static HRESULT __stdcall surfaceAttached(FakeSurface *surface, void *, FakeSurface **out)
{
    if (!surface->back) surface->back = createSurface(surface->width, surface->height, DDSCAPS_BACKBUFFER);
    *out = surface->back;
    return 0;
}

static HRESULT __stdcall surfaceGetDC(FakeSurface *, HDC *dc)
{
    *dc = CreateCompatibleDC(0);
    return 0;
}

static HRESULT __stdcall surfaceReleaseDC(FakeSurface *, HDC dc)
{
    DeleteDC(dc);
    return 0;
}

static HRESULT __stdcall drawCreateSurface(void *, DDSURFACEDESC2 *desc, FakeSurface **out, IUnknown *)
{
    bool sized = (desc->dwFlags & DDSD_WIDTH) && (desc->dwFlags & DDSD_HEIGHT);
    *out = createSurface(sized ? desc->dwWidth : ScreenWidth, sized ? desc->dwHeight : ScreenHeight, desc->ddsCaps.dwCaps);
    return 0;
}

static HRESULT __stdcall drawCreateClipper(void *, DWORD, void **out, IUnknown *)
{
    *out = &g_clipper;
    return 0;
}

static HRESULT __stdcall drawDisplayMode(void *, DDSURFACEDESC2 *desc)
{
    FakeSurface screen = { 0, ScreenWidth, ScreenHeight };
    return surfaceDescribe(&screen, desc);
}

static HRESULT __stdcall drawVideoMemory(void *, void *, DWORD *total, DWORD *available)
{
    if (total) *total = 64 << 20;
    if (available) *available = 64 << 20;
    return 0;
}

static HRESULT WINAPI fakeDirectDrawCreateEx(GUID *, void **out, REFIID, IUnknown *)
{
    static void **draw = g_drawTable;
    fillTable(g_drawTable, "200034324402121111102523200232");
    g_drawTable[0] = comSame;
    g_drawTable[1] = g_drawTable[2] = comReference;
    g_drawTable[4] = drawCreateClipper;
    g_drawTable[6] = drawCreateSurface;
    g_drawTable[12] = drawDisplayMode;
    g_drawTable[23] = drawVideoMemory;
    fillTable(g_surfaceTable, "2001153522322111211211120410122115121112431101111");
    g_surfaceTable[0] = comSame;
    g_surfaceTable[1] = g_surfaceTable[2] = comReference;
    g_surfaceTable[12] = surfaceAttached;
    g_surfaceTable[17] = surfaceGetDC;
    g_surfaceTable[21] = surfaceFormat;
    g_surfaceTable[22] = surfaceDescribe;
    g_surfaceTable[25] = surfaceLock;
    g_surfaceTable[26] = surfaceReleaseDC;
    fillTable(g_clipperTable, "200312122");
    g_clipperTable[0] = comSame;
    g_clipperTable[1] = g_clipperTable[2] = comReference;
    *out = &draw;
    return 0;
}

// ---------------------------------------------------------------- DirectSound

// A buffer plays by the clock: its cursor is where that much time takes it.
struct FakeBuffer {
    void **table;
    void **notifyTable;         // the IDirectSoundNotify of the same buffer
    BYTE *data;
    DWORD size, bytesPerSecond, frequency, start, offset;
    LONG volume, pan;
    bool playing, looping;
    DSBPOSITIONNOTIFY notify[32];
    DWORD notifyCount, notified;     // `notified`: bytes played up to the last check
    FakeBuffer *next;
};

static void *g_soundTable[12], *g_bufferTable[24], *g_notifyTable[4];
static FakeBuffer *g_buffers;

static DWORD played(FakeBuffer *b)
{
    return b->offset + (DWORD)((ULONGLONG)(g_now - b->start) * b->bytesPerSecond / 1000);
}

static void settle(FakeBuffer *b)
{
    if (b->playing && !b->looping && played(b) >= b->size) {
        b->playing = false;
        b->offset = 0;
    }
}

static HRESULT __stdcall bufferQuery(FakeBuffer *b, REFIID iid, void **out)
{
    static const GUID notify = { 0xb0210783, 0x89cd, 0x11d0, { 0xaf, 0x08, 0x00, 0xa0, 0xc9, 0x25, 0xcd, 0x16 } };
    *out = IsEqualGUID(iid, notify) ? (void *)&b->notifyTable : (void *)b;
    return 0;
}

static HRESULT __stdcall notifyPositions(void **self, DWORD count, const DSBPOSITIONNOTIFY *positions)
{
    FakeBuffer *b = (FakeBuffer *)((BYTE *)self - offsetof(FakeBuffer, notifyTable));
    b->notifyCount = count < 32 ? count : 32;
    memcpy(b->notify, positions, b->notifyCount * sizeof *positions);
    return 0;
}

static HRESULT __stdcall bufferPosition(FakeBuffer *b, DWORD *play, DWORD *write)
{
    settle(b);
    DWORD at = b->size ? (b->playing ? played(b) : b->offset) % b->size : 0;
    if (play) *play = at;
    if (write) *write = at;
    return 0;
}

static HRESULT __stdcall bufferSetPosition(FakeBuffer *b, DWORD position)
{
    b->offset = b->notified = position;
    b->start = g_now;
    return 0;
}

static HRESULT __stdcall bufferStatus(FakeBuffer *b, DWORD *status)
{
    settle(b);
    *status = b->playing ? DSBSTATUS_PLAYING | (b->looping ? DSBSTATUS_LOOPING : 0) : 0;
    return 0;
}

static HRESULT __stdcall bufferPlay(FakeBuffer *b, DWORD, DWORD, DWORD flags)
{
    settle(b);
    if (!b->playing) {
        b->start = g_now;
        b->notified = b->offset;
    }
    b->playing = true;
    b->looping = (flags & DSBPLAY_LOOPING) != 0;
    return 0;
}

static HRESULT __stdcall bufferStop(FakeBuffer *b)
{
    settle(b);
    if (b->playing && b->size) b->offset = played(b) % b->size;
    b->playing = false;
    for (DWORD i = 0; i < b->notifyCount; ++i)
        if (b->notify[i].dwOffset == DSBPN_OFFSETSTOP) SetEvent(b->notify[i].hEventNotify);
    return 0;
}

static HRESULT __stdcall bufferLock(FakeBuffer *b, DWORD offset, DWORD bytes, void **first, DWORD *firstSize,
                                    void **second, DWORD *secondSize, DWORD flags)
{
    if (flags & DSBLOCK_ENTIREBUFFER) bytes = b->size;
    if (offset >= b->size || bytes > b->size) return DSERR_INVALIDPARAM;
    DWORD head = bytes < b->size - offset ? bytes : b->size - offset;
    *first = b->data + offset;
    *firstSize = head;
    if (second) *second = head < bytes ? b->data : 0;
    if (secondSize) *secondSize = bytes - head;
    return 0;
}

static HRESULT __stdcall bufferGetVolume(FakeBuffer *b, LONG *out) { *out = b->volume; return 0; }
static HRESULT __stdcall bufferSetVolume(FakeBuffer *b, LONG value) { b->volume = value; return 0; }
static HRESULT __stdcall bufferGetPan(FakeBuffer *b, LONG *out) { *out = b->pan; return 0; }
static HRESULT __stdcall bufferSetPan(FakeBuffer *b, LONG value) { b->pan = value; return 0; }
static HRESULT __stdcall bufferGetFrequency(FakeBuffer *b, DWORD *out) { *out = b->frequency; return 0; }

static HRESULT __stdcall bufferSetFrequency(FakeBuffer *b, DWORD value)
{
    if (!value || !b->frequency) return 0;
    DWORD at;
    bufferPosition(b, &at, 0);
    bufferSetPosition(b, at);
    b->bytesPerSecond = (DWORD)((ULONGLONG)b->bytesPerSecond * value / b->frequency);
    b->frequency = value;
    return 0;
}

static HRESULT __stdcall bufferCaps(FakeBuffer *b, DSBCAPS *caps)
{
    caps->dwBufferBytes = b->size;
    return 0;
}

static HRESULT __stdcall soundCreateBuffer(void *, const DSBUFFERDESC *desc, FakeBuffer **out, IUnknown *)
{
    FakeBuffer *b = (FakeBuffer *)zeroed(sizeof(FakeBuffer));
    b->table = g_bufferTable;
    b->notifyTable = g_notifyTable;
    b->size = desc->dwBufferBytes ? desc->dwBufferBytes : 0x1000;       // 0: the primary buffer
    b->data = (BYTE *)zeroed(b->size);
    b->frequency = desc->lpwfxFormat ? desc->lpwfxFormat->nSamplesPerSec : 22050;
    b->bytesPerSecond = desc->lpwfxFormat ? desc->lpwfxFormat->nAvgBytesPerSec : 88200;
    b->next = g_buffers;
    g_buffers = b;
    *out = b;
    return 0;
}

static HRESULT WINAPI fakeDirectSoundCreate8(const GUID *, void **out, IUnknown *)
{
    static void **sound = g_soundTable;
    fillTable(g_soundTable, "200312201111");
    g_soundTable[0] = comSame;
    g_soundTable[1] = g_soundTable[2] = comReference;
    g_soundTable[3] = soundCreateBuffer;
    fillTable(g_bufferTable, "200123111127311111040334");
    g_bufferTable[0] = bufferQuery;
    g_bufferTable[1] = g_bufferTable[2] = comReference;
    g_bufferTable[3] = bufferCaps;
    g_bufferTable[4] = bufferPosition;
    g_bufferTable[6] = bufferGetVolume;
    g_bufferTable[7] = bufferGetPan;
    g_bufferTable[8] = bufferGetFrequency;
    g_bufferTable[9] = bufferStatus;
    g_bufferTable[11] = bufferLock;
    g_bufferTable[12] = bufferPlay;
    g_bufferTable[13] = bufferSetPosition;
    g_bufferTable[15] = bufferSetVolume;
    g_bufferTable[16] = bufferSetPan;
    g_bufferTable[17] = bufferSetFrequency;
    g_bufferTable[18] = bufferStop;
    fillTable(g_notifyTable, "2002");
    g_notifyTable[1] = g_notifyTable[2] = comReference;
    g_notifyTable[3] = notifyPositions;
    *out = &sound;
    return 0;
}

// Signals the notification events the play cursors passed since the last call.
static void runBuffers()
{
    for (FakeBuffer *b = g_buffers; b; b = b->next) {
        if (!b->playing || !b->size) continue;
        DWORD now = played(b);
        for (DWORD i = 0; i < b->notifyCount; ++i) {
            DWORD at = b->notify[i].dwOffset;
            if (at == DSBPN_OFFSETSTOP) {
                if (!b->looping && now >= b->size) SetEvent(b->notify[i].hEventNotify);
                continue;
            }
            for (DWORD turn = b->notified / b->size * b->size; turn + at <= now; turn += b->size)
                if (turn + at > b->notified || (b->notified == 0 && at == 0)) SetEvent(b->notify[i].hEventNotify);
        }
        b->notified = now;
        settle(b);
    }
}

// ---------------------------------------------------------------- DirectInput

// A keyboard and a mouse that nobody touches.
static void *g_inputTable[11], *g_deviceTable[32];
static void **g_inputDevice = g_deviceTable;

static HRESULT __stdcall inputCreateDevice(void *, REFGUID, void **out, IUnknown *)
{
    *out = &g_inputDevice;
    return 0;
}

static HRESULT __stdcall deviceState(void *, DWORD size, void *state)
{
    memset(state, 0, size);
    return 0;
}

static HRESULT __stdcall deviceData(void *, DWORD, void *, DWORD *count, DWORD)
{
    *count = 0;
    return 0;
}

static HRESULT WINAPI fakeDirectInput8Create(HINSTANCE, DWORD, REFIID, void **out, IUnknown *)
{
    static void **input = g_inputTable;
    fillTable(g_inputTable, "20034122354");
    g_inputTable[0] = comSame;
    g_inputTable[1] = g_inputTable[2] = comReference;
    g_inputTable[3] = inputCreateDevice;
    fillTable(g_deviceTable, "20013220024112312343211310444331");
    g_deviceTable[0] = comSame;
    g_deviceTable[1] = g_deviceTable[2] = comReference;
    g_deviceTable[9] = deviceState;
    g_deviceTable[10] = deviceData;
    *out = &input;
    return 0;
}

// ---------------------------------------------------------------- Windows timers and threads

struct FakeTimer { UINT period; DWORD due; LPTIMECALLBACK callback; DWORD_PTR user; UINT flags; };
static FakeTimer g_timers[64];

static MMRESULT WINAPI fakeTimeSetEvent(UINT delay, UINT, LPTIMECALLBACK callback, DWORD_PTR user, UINT flags)
{
    for (int i = 0; i < 64; ++i) {
        if (g_timers[i].callback) continue;
        FakeTimer timer = { delay ? delay : 1, g_now + (delay ? delay : 1), callback, user, flags };
        g_timers[i] = timer;
        return i + 1;
    }
    return 0;
}

static MMRESULT WINAPI fakeTimeKillEvent(UINT id)
{
    if (id - 1 < 64) g_timers[id - 1].callback = 0;
    return TIMERR_NOERROR;
}

static DWORD WINAPI fakeTimeGetTime() { return g_now; }

static BOOL WINAPI fakeCounter(LARGE_INTEGER *out)
{
    out->QuadPart = (LONGLONG)g_now * 1000;
    return TRUE;
}

static BOOL WINAPI fakeFrequency(LARGE_INTEGER *out)
{
    out->QuadPart = 1000000;
    return TRUE;
}

// The engines' threads poll the mouse and pump sound; neither may run beside a case.
static HANDLE WINAPI fakeCreateThread(LPSECURITY_ATTRIBUTES, SIZE_T, LPTHREAD_START_ROUTINE, void *, DWORD, DWORD *id)
{
    if (id) *id = 1;
    return CreateEventA(0, TRUE, FALSE, 0);
}

static HRESULT WINAPI noClass(REFCLSID, IUnknown *, DWORD, REFIID, void **out)
{
    *out = 0;
    return REGDB_E_CLASSNOTREG;
}

// Moves the clock by `ms` and lets everything that depends on it catch up, a millisecond
// at a time, so callbacks come in the order they would.
static void advanceDevices(DWORD ms)
{
    for (DWORD end = g_now + ms; g_now != end;) {
        ++g_now;
        for (int i = 0; i < 64; ++i) {
            FakeTimer timer = g_timers[i];
            if (!timer.callback || timer.due != g_now) continue;
            if (timer.flags & TIME_PERIODIC) g_timers[i].due += timer.period; else g_timers[i].callback = 0;
            if (timer.flags & (TIME_CALLBACK_EVENT_SET | TIME_CALLBACK_EVENT_PULSE)) SetEvent((HANDLE)timer.callback);
            else timer.callback(i + 1, 0, timer.user, 0, 0);
        }
    }
    runBuffers();
}
