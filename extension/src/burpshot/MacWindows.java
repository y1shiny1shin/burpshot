package burpshot;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BOOLEAN;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * macOS window-server introspection via the Java Foreign Function &amp; Memory API (no JNI, no
 * external helper binary): lists CoreGraphics windows of a PID (window id, layer, on-screen flag,
 * bounds in screen points) and checks/requests the Screen Recording permission. Used by the
 * "window" mode of burp_browser_screenshot to locate the Chromium window (and any JS dialog
 * window) for `screencapture -l&lt;windowid&gt;`.
 */
public final class MacWindows {
    public static final class Win {
        public int id;
        public int layer;
        public boolean onscreen;
        public double x, y, w, h;

        public double area() {
            return Math.max(0, w) * Math.max(0, h);
        }
    }

    private static final boolean SUPPORTED;
    private static MethodHandle hList, hPreflight, hRequest, hArrCount, hArrGet, hDictGet, hNumGet, hCGRect, hRelease;
    private static MemorySegment kPid, kNum, kBounds, kLayer, kOnscreen;

    static {
        boolean ok = false;
        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            if (os.contains("mac")) {
                Linker linker = Linker.nativeLinker();
                SymbolLookup cg = SymbolLookup.libraryLookup("/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics", Arena.global());
                SymbolLookup cf = SymbolLookup.libraryLookup("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", Arena.global());
                hList = linker.downcallHandle(cg.find("CGWindowListCopyWindowInfo").orElseThrow(), FunctionDescriptor.of(ADDRESS, JAVA_INT, JAVA_INT));
                hPreflight = linker.downcallHandle(cg.find("CGPreflightScreenCaptureAccess").orElseThrow(), FunctionDescriptor.of(JAVA_BOOLEAN));
                hRequest = linker.downcallHandle(cg.find("CGRequestScreenCaptureAccess").orElseThrow(), FunctionDescriptor.of(JAVA_BOOLEAN));
                hArrCount = linker.downcallHandle(cf.find("CFArrayGetCount").orElseThrow(), FunctionDescriptor.of(JAVA_LONG, ADDRESS));
                hArrGet = linker.downcallHandle(cf.find("CFArrayGetValueAtIndex").orElseThrow(), FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_LONG));
                hDictGet = linker.downcallHandle(cf.find("CFDictionaryGetValue").orElseThrow(), FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
                hNumGet = linker.downcallHandle(cf.find("CFNumberGetValue").orElseThrow(), FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, JAVA_INT, ADDRESS));
                hCGRect = linker.downcallHandle(cg.find("CGRectMakeWithDictionaryRepresentation").orElseThrow(), FunctionDescriptor.of(JAVA_BOOLEAN, ADDRESS, ADDRESS));
                hRelease = linker.downcallHandle(cf.find("CFRelease").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS));
                kPid = key(cg, "kCGWindowOwnerPID");
                kNum = key(cg, "kCGWindowNumber");
                kBounds = key(cg, "kCGWindowBounds");
                kLayer = key(cg, "kCGWindowLayer");
                kOnscreen = key(cg, "kCGWindowIsOnscreen");
                ok = true;
            }
        } catch (Throwable t) {
            ok = false;
        }
        SUPPORTED = ok;
    }

    private MacWindows() {}

    private static MemorySegment key(SymbolLookup cg, String name) {
        // Exported constant: the symbol address holds a CFStringRef value.
        return cg.find(name).orElseThrow().reinterpret(8).get(ADDRESS, 0);
    }

    public static boolean available() {
        return SUPPORTED;
    }

    /** True if the calling process already has Screen Recording permission. */
    public static boolean preflight() {
        if (!SUPPORTED) return false;
        try { return (boolean) hPreflight.invoke(); } catch (Throwable t) { return false; }
    }

    /** Triggers the system "wants to record this computer's screen" prompt (if not yet decided). */
    public static boolean request() {
        if (!SUPPORTED) return false;
        try { return (boolean) hRequest.invoke(); } catch (Throwable t) { return false; }
    }

    /** All CoreGraphics windows (any layer) owned by the given PID. */
    public static List<Win> listWindowsForPid(long pid) {
        List<Win> out = new ArrayList<>();
        if (!SUPPORTED) return out;
        MemorySegment arr = null;
        try {
            arr = (MemorySegment) hList.invoke(0, 0); // kCGWindowListOptionAll, kCGNullWindowID
            if (arr == null || arr.address() == 0) return out;
            long n = (long) hArrCount.invoke(arr);
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment rect = arena.allocate(32);
                MemorySegment numOut = arena.allocate(8);
                for (long i = 0; i < n; i++) {
                    MemorySegment dict = (MemorySegment) hArrGet.invoke(arr, i);
                    if (dict == null || dict.address() == 0) continue;
                    if (intVal(arena, numOut, hDictGet.invoke(dict, kPid)) != (int) pid) continue;
                    Win w = new Win();
                    w.id = intVal(arena, numOut, hDictGet.invoke(dict, kNum));
                    w.layer = intVal(arena, numOut, hDictGet.invoke(dict, kLayer));
                    MemorySegment on = (MemorySegment) hDictGet.invoke(dict, kOnscreen);
                    w.onscreen = on != null && on.address() != 0;
                    MemorySegment bdict = (MemorySegment) hDictGet.invoke(dict, kBounds);
                    if (bdict != null && bdict.address() != 0 && (boolean) hCGRect.invoke(bdict, rect)) {
                        w.x = rect.get(JAVA_DOUBLE, 0);
                        w.y = rect.get(JAVA_DOUBLE, 8);
                        w.w = rect.get(JAVA_DOUBLE, 16);
                        w.h = rect.get(JAVA_DOUBLE, 24);
                    }
                    out.add(w);
                }
            }
        } catch (Throwable ignored) {
            // fall through with whatever was collected
        } finally {
            if (arr != null && arr.address() != 0) {
                try { hRelease.invoke(arr); } catch (Throwable ignored) {}
            }
        }
        return out;
    }

    private static int intVal(Arena arena, MemorySegment out, Object ptrObj) throws Throwable {
        MemorySegment ptr = (MemorySegment) ptrObj;
        if (ptr == null || ptr.address() == 0) return -1;
        hNumGet.invoke(ptr, 11, out); // kCFNumberLongLongType = 11
        return (int) out.get(JAVA_LONG, 0);
    }
}
