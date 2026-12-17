"""
WinUsbPrintIO — двонаправлений доступ до USB-принтера на Windows через
стандартний драйвер usbprint.sys (без Zadig/libusb). ЕКСПЕРИМЕНТАЛЬНО.

Шукає інтерфейс GUID_DEVINTERFACE_USBPRINT з VID 04B8 (Epson), відкриває його
через CreateFile з OVERLAPPED і дає read()/write() з тайм-аутом — так, як
очікує reinkpy.d4.D4Link.
"""
import ctypes, ctypes.wintypes as wt, logging, uuid

log = logging.getLogger("winusbprint")

GUID_USBPRINT = uuid.UUID("28d78fad-5a12-11d1-ae5b-0000f80367c1")
DIGCF_PRESENT, DIGCF_DEVICEINTERFACE = 0x02, 0x10
GENERIC_RW = 0x80000000 | 0x40000000
FILE_SHARE_RW = 0x01 | 0x02
OPEN_EXISTING = 3
FILE_FLAG_OVERLAPPED = 0x40000000
INVALID_HANDLE = wt.HANDLE(-1).value
ERROR_IO_PENDING = 997
WAIT_OBJECT_0, WAIT_TIMEOUT = 0, 0x102


class GUID(ctypes.Structure):
    _fields_ = [("Data1", wt.DWORD), ("Data2", wt.WORD), ("Data3", wt.WORD),
                ("Data4", ctypes.c_ubyte * 8)]

    @classmethod
    def from_uuid(cls, u):
        g = cls()
        ctypes.memmove(ctypes.byref(g), u.bytes_le, 16)
        return g


class SP_DEVICE_INTERFACE_DATA(ctypes.Structure):
    _fields_ = [("cbSize", wt.DWORD), ("InterfaceClassGuid", GUID),
                ("Flags", wt.DWORD), ("Reserved", ctypes.c_void_p)]


class OVERLAPPED(ctypes.Structure):
    _fields_ = [("Internal", ctypes.c_void_p), ("InternalHigh", ctypes.c_void_p),
                ("Offset", wt.DWORD), ("OffsetHigh", wt.DWORD), ("hEvent", wt.HANDLE)]


def _apis():
    sa = ctypes.WinDLL("setupapi", use_last_error=True)
    k = ctypes.WinDLL("kernel32", use_last_error=True)
    sa.SetupDiGetClassDevsW.restype = wt.HANDLE
    sa.SetupDiGetClassDevsW.argtypes = [ctypes.POINTER(GUID), wt.LPCWSTR, wt.HWND, wt.DWORD]
    sa.SetupDiEnumDeviceInterfaces.argtypes = [wt.HANDLE, ctypes.c_void_p, ctypes.POINTER(GUID),
                                               wt.DWORD, ctypes.POINTER(SP_DEVICE_INTERFACE_DATA)]
    sa.SetupDiGetDeviceInterfaceDetailW.argtypes = [wt.HANDLE, ctypes.POINTER(SP_DEVICE_INTERFACE_DATA),
                                                    ctypes.c_void_p, wt.DWORD,
                                                    ctypes.POINTER(wt.DWORD), ctypes.c_void_p]
    sa.SetupDiDestroyDeviceInfoList.argtypes = [wt.HANDLE]
    k.CreateFileW.restype = wt.HANDLE
    k.CreateFileW.argtypes = [wt.LPCWSTR, wt.DWORD, wt.DWORD, ctypes.c_void_p,
                              wt.DWORD, wt.DWORD, wt.HANDLE]
    k.CreateEventW.restype = wt.HANDLE
    k.CreateEventW.argtypes = [ctypes.c_void_p, wt.BOOL, wt.BOOL, wt.LPCWSTR]
    for name in ("ReadFile", "WriteFile"):
        getattr(k, name).argtypes = [wt.HANDLE, ctypes.c_void_p, wt.DWORD,
                                     ctypes.POINTER(wt.DWORD), ctypes.POINTER(OVERLAPPED)]
    k.GetOverlappedResult.argtypes = [wt.HANDLE, ctypes.POINTER(OVERLAPPED),
                                      ctypes.POINTER(wt.DWORD), wt.BOOL]
    k.WaitForSingleObject.argtypes = [wt.HANDLE, wt.DWORD]
    k.CancelIo.argtypes = [wt.HANDLE]
    k.CloseHandle.argtypes = [wt.HANDLE]
    return sa, k


def list_paths():
    """Шляхи всіх USB-принтерів, напр. \\\\?\\usb#vid_04b8&pid_1234#...#{28d78fad-...}"""
    sa, _ = _apis()
    g = GUID.from_uuid(GUID_USBPRINT)
    h = sa.SetupDiGetClassDevsW(ctypes.byref(g), None, None, DIGCF_PRESENT | DIGCF_DEVICEINTERFACE)
    if h == INVALID_HANDLE:
        raise ctypes.WinError(ctypes.get_last_error())
    paths = []
    try:
        i = 0
        while True:
            d = SP_DEVICE_INTERFACE_DATA(cbSize=ctypes.sizeof(SP_DEVICE_INTERFACE_DATA))
            if not sa.SetupDiEnumDeviceInterfaces(h, None, ctypes.byref(g), i, ctypes.byref(d)):
                break
            need = wt.DWORD()
            sa.SetupDiGetDeviceInterfaceDetailW(h, ctypes.byref(d), None, 0, ctypes.byref(need), None)
            buf = ctypes.create_string_buffer(need.value)
            # cbSize структури SP_DEVICE_INTERFACE_DETAIL_DATA_W: 8 на x64, 6 на x86
            ctypes.c_uint32.from_buffer(buf).value = 8 if ctypes.sizeof(ctypes.c_void_p) == 8 else 6
            if sa.SetupDiGetDeviceInterfaceDetailW(h, ctypes.byref(d), buf, need, None, None):
                paths.append(ctypes.wstring_at(ctypes.addressof(buf) + 4))
            i += 1
    finally:
        sa.SetupDiDestroyDeviceInfoList(h)
    return paths


class WinUsbPrintIO:

    def __init__(self, path, timeout_ms=800):
        self.path = path
        self.timeout_ms = timeout_ms
        self._h = None
        self._n = 0
        self._sa, self._k = _apis()

    @classmethod
    def find(cls, vid="vid_04b8"):
        paths = [p for p in list_paths() if vid in p.lower()]
        if not paths:
            raise RuntimeError("USB-принтер Epson не знайдено (перевірте кабель і драйвер)")
        log.info("Використовую %s", paths[0])
        return cls(paths[0])

    @property
    def info(self):
        return {"file_path": self.path}

    def __enter__(self):
        if self._n == 0:
            h = self._k.CreateFileW(self.path, GENERIC_RW, FILE_SHARE_RW, None,
                                    OPEN_EXISTING, FILE_FLAG_OVERLAPPED, None)
            if h == INVALID_HANDLE:
                raise ctypes.WinError(ctypes.get_last_error())
            self._h = h
            self._ev = self._k.CreateEventW(None, True, False, None)
        self._n += 1
        return self

    def __exit__(self, *exc):
        self._n -= 1
        if self._n == 0:
            self._k.CloseHandle(self._ev)
            self._k.CloseHandle(self._h)
            self._h = None

    def _io(self, fn, buf, size):
        ov = OVERLAPPED(hEvent=self._ev)
        done = wt.DWORD()
        ok = fn(self._h, buf, size, None, ctypes.byref(ov))
        if not ok:
            err = ctypes.get_last_error()
            if err != ERROR_IO_PENDING:
                raise ctypes.WinError(err)
            if self._k.WaitForSingleObject(self._ev, self.timeout_ms) == WAIT_TIMEOUT:
                self._k.CancelIo(self._h)
                self._k.GetOverlappedResult(self._h, ctypes.byref(ov), ctypes.byref(done), True)
                return 0
        self._k.GetOverlappedResult(self._h, ctypes.byref(ov), ctypes.byref(done), True)
        return done.value

    def write(self, data):
        buf = ctypes.create_string_buffer(bytes(data), len(data))
        return self._io(self._k.WriteFile, buf, len(data))

    def read(self, size=None):
        size = size or 4096
        buf = ctypes.create_string_buffer(size)
        n = self._io(self._k.ReadFile, buf, size)
        return buf.raw[:n]

    def __str__(self):
        return f"winport:{self.path}"
