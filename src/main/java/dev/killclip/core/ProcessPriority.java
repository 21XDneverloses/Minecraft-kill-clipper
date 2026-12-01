package dev.killclip.core;

import java.util.Locale;

/** Runs FFmpeg below normal priority so the game always gets the CPU first. */
public final class ProcessPriority {
   private static final int BELOW_NORMAL_PRIORITY_CLASS = 0x4000;
   private static final int IDLE_PRIORITY_CLASS = 0x0040;

   private ProcessPriority() {
   }

   /** Below normal: for the recorder, which has to keep up in real time. */
   public static void lower(Process process) {
      set(process, BELOW_NORMAL_PRIORITY_CLASS, 10);
   }

   /**
    * Lowest: for work that can take as long as it needs, like the highlight reel. It only gets the CPU time the game
    * and the recorder leave over, so it can never make the game stutter.
    */
   public static void background(Process process) {
      set(process, IDLE_PRIORITY_CLASS, 19);
   }

   /**
    * How many threads background FFmpeg work may use: half the logical cores (2 to 8). Leaving the other half free
    * keeps the cores the game's own threads run on, and their hyper-threading twins, out of the encode.
    */
   public static int backgroundThreads() {
      return backgroundThreads(Runtime.getRuntime().availableProcessors());
   }

   public static int backgroundThreads(int cores) {
      return Math.max(2, Math.min(8, cores / 2));
   }

   private static void set(Process process, int windowsClass, int nice) {
      try {
         if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            Windows.set((int)process.pid(), windowsClass);
         } else {
            new ProcessBuilder("renice", "-n", String.valueOf(nice), "-p", String.valueOf(process.pid()))
               .redirectOutput(ProcessBuilder.Redirect.DISCARD)
               .redirectError(ProcessBuilder.Redirect.DISCARD)
               .start();
         }
      } catch (Throwable ignored) {
         // Best effort: FFmpeg still works at normal priority.
      }
   }

   /** Separate class so JNA (shipped with Minecraft) is only loaded on Windows. */
   private static final class Windows {
      static void set(int pid, int priorityClass) {
         com.sun.jna.platform.win32.Kernel32 kernel = com.sun.jna.platform.win32.Kernel32.INSTANCE;
         com.sun.jna.platform.win32.WinNT.HANDLE handle = kernel.OpenProcess(com.sun.jna.platform.win32.WinNT.PROCESS_SET_INFORMATION, false, pid);
         if (handle != null) {
            kernel.SetPriorityClass(handle, new com.sun.jna.platform.win32.WinDef.DWORD(priorityClass));
            kernel.CloseHandle(handle);
         }
      }
   }
}
