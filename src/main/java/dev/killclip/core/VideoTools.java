package dev.killclip.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** FFmpeg helpers for the clip editor: length, preview frames, and trimming or converting any video. */
public final class VideoTools {
   /** Video types the editor lists and can import. */
   public static final Set<String> VIDEO_TYPES = Set.of("mp4", "mov", "mkv", "avi", "webm", "m4v", "flv", "wmv", "ts");
   private static final Pattern DURATION = Pattern.compile("Duration: (\\d+):(\\d+):(\\d+(?:\\.\\d+)?)");

   private VideoTools() {
   }

   public static boolean isVideo(Path file) {
      return VIDEO_TYPES.contains(extension(file));
   }

   public static String extension(Path file) {
      String name = file.getFileName().toString();
      int dot = name.lastIndexOf('.');
      return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
   }

   /** Length in seconds, or -1 if FFmpeg can't read it. */
   public static double duration(String ffmpeg, Path video) throws IOException, InterruptedException {
      Process process = new ProcessBuilder(ffmpeg, "-hide_banner", "-nostdin", "-i", video.toString())
         .redirectErrorStream(true)
         .start();
      String output = new String(process.getInputStream().readAllBytes());
      process.waitFor(20L, TimeUnit.SECONDS);
      Matcher m = DURATION.matcher(output);
      if (!m.find()) {
         return -1.0;
      }

      return Integer.parseInt(m.group(1)) * 3600.0 + Integer.parseInt(m.group(2)) * 60.0 + Double.parseDouble(m.group(3));
   }

   /** Saves one frame at {@code seconds} as a PNG {@code width} pixels wide. */
   public static void frame(String ffmpeg, Path video, double seconds, int width, Path png) throws IOException, InterruptedException {
      run(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-ss", seconds(seconds), "-i", video.toString(),
         "-frames:v", "1", "-vf", "scale=" + width + ":-2", png.toString()), 30L);
      if (!Files.isRegularFile(png)) {
         throw new IOException("no frame at " + seconds(seconds) + " s");
      }
   }

   /**
    * Cuts [start, end] seconds out of {@code input} into {@code output}, whose extension picks the file type.
    * Copies the streams when possible (fast, no quality loss), otherwise re-encodes to H.264 and AAC.
    */
   public static void trim(String ffmpeg, Path input, double start, double end, Path output) throws IOException, InterruptedException {
      Files.deleteIfExists(output);
      List<String> base = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
         "-ss", seconds(start), "-t", seconds(Math.max(0.1, end - start)), "-i", input.toString()));
      String type = extension(output);
      boolean quickTime = type.equals("mp4") || type.equals("mov");
      List<String> copy = new ArrayList<>(base);
      copy.addAll(List.of("-c", "copy"));
      if (quickTime) {
         copy.addAll(List.of("-movflags", "+faststart"));
      }

      copy.add(output.toString());
      if (run(copy, 120L) && Files.isRegularFile(output) && Files.size(output) > 0L) {
         return;
      }

      List<String> encode = new ArrayList<>(base);
      encode.addAll(List.of("-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "160k"));
      if (quickTime) {
         encode.addAll(List.of("-movflags", "+faststart"));
      }

      encode.add(output.toString());
      if (!run(encode, 600L) || !Files.isRegularFile(output)) {
         throw new IOException("FFmpeg could not convert " + input.getFileName());
      }
   }

   /** Makes a vertical 9:16 copy for Shorts, TikTok and Reels: the middle of the picture, full height. */
   public static void vertical(String ffmpeg, Path input, Path output) throws IOException, InterruptedException {
      Files.deleteIfExists(output);
      List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-i", input.toString(),
         "-vf", "crop=trunc(ih*9/16/2)*2:ih,scale=-2:'min(1920,ih)'", "-c:v", "libx264", "-preset", "veryfast", "-crf", "20",
         "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "160k"));
      String type = extension(output);
      if (type.equals("mp4") || type.equals("mov")) {
         cmd.addAll(List.of("-movflags", "+faststart"));
      }

      cmd.add(output.toString());
      if (!run(cmd, 600L) || !Files.isRegularFile(output)) {
         throw new IOException("FFmpeg could not make the vertical video");
      }
   }

   /**
    * Re-encodes a video so it fits in {@code maxBytes} (Discord's upload limit), as H.264 MP4. Returns
    * {@code input} itself when it already fits.
    */
   public static Path fitSize(String ffmpeg, Path input, long maxBytes, Path output) throws IOException, InterruptedException {
      if (Files.size(input) <= maxBytes && extension(input).equals("mp4")) {
         return input;
      }

      double seconds = Math.max(1.0, duration(ffmpeg, input));
      long audioBits = 96_000L;
      // Leave 8% for the container; never go below a watchable rate.
      long videoBits = Math.max(300_000L, (long)(maxBytes * 8 * 0.92 / seconds) - audioBits);
      String height = videoBits < 1_500_000L ? "720" : "1080";
      // A 2-minute clip gets about 0.6 Mbps; spread over 120 frames a second that is a blur, so lower the frame rate.
      String fps = videoBits < 1_000_000L ? "30" : videoBits < 3_000_000L ? "60" : null;
      for (long bits = videoBits; bits >= 200_000L; bits = bits * 3 / 4) {
         Files.deleteIfExists(output);
         List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-i", input.toString(),
            "-vf", "scale=-2:'min(" + height + ",ih)'"));
         if (fps != null) {
            cmd.addAll(List.of("-r", fps));
         }

         cmd.addAll(List.of("-c:v", "libx264", "-preset", "veryfast", "-b:v", String.valueOf(bits),
            "-maxrate", String.valueOf(bits * 3 / 2), "-bufsize", String.valueOf(bits * 2), "-pix_fmt", "yuv420p",
            "-c:a", "aac", "-b:a", "96k", "-movflags", "+faststart", output.toString()));
         if (run(cmd, 600L) && Files.isRegularFile(output) && Files.size(output) <= maxBytes) {
            return output;
         }
      }

      throw new IOException("could not make the clip small enough to upload");
   }

   /** One stretch of the source audio: [startSec, endSec) played at {@code speed}. */
   public record AudioPart(double startSec, double endSec, double speed) {
      /** A gap of silence {@code seconds} long, for a freeze-frame. */
      public static AudioPart silence(double seconds) {
         return new AudioPart(0.0, seconds, 0.0);
      }
   }

   /**
    * Puts a silent gap into the sound at each freeze-frame: {@code at} are positions in the source (seconds, sorted),
    * {@code lengths} how long each one holds. The part playing at that moment is cut in two around the gap.
    */
   public static List<AudioPart> withSilences(List<AudioPart> parts, List<Double> at, List<Double> lengths) {
      List<AudioPart> out = new ArrayList<>(parts);
      for (int f = 0; f < at.size(); f++) {
         double t = at.get(f);
         for (int i = 0; i < out.size(); i++) {
            AudioPart part = out.get(i);
            if (part.speed() <= 0.0 || t <= part.startSec() - 1e-6 || t > part.endSec() + 1e-6) {
               continue;
            }

            List<AudioPart> replaced = new ArrayList<>();
            if (t > part.startSec() + 1e-6) {
               replaced.add(new AudioPart(part.startSec(), t, part.speed()));
            }

            replaced.add(AudioPart.silence(lengths.get(f)));
            if (t < part.endSec() - 1e-6) {
               replaced.add(new AudioPart(t, part.endSec(), part.speed()));
            }

            out.remove(i);
            out.addAll(i, replaced);
            break;
         }
      }

      return out;
   }

   /**
    * Adds sound to a frame-by-frame export: the parts of {@code source}'s audio (the original clip) are cut,
    * sped up or slowed down like the edit, joined, and put under {@code video}'s picture in {@code output}.
    * Returns false when the source has no usable audio (then nothing is written).
    */
   public static boolean withAudio(String ffmpeg, Path video, Path source, List<AudioPart> parts, boolean hevc, Path output) throws IOException, InterruptedException {
      if (parts.isEmpty() || !hasAudio(ffmpeg, source)) {
         return false;
      }

      // Parts with speed 0 are silence (a freeze-frame): they take no sound from the clip.
      int sourced = (int)parts.stream().filter(p -> p.speed() > 0.0).count();
      StringBuilder graph = new StringBuilder();
      if (sourced > 0) {
         graph.append("[1:a]asetpts=PTS-STARTPTS");
         if (sourced > 1) {
            graph.append(",asplit=").append(sourced);
         }

         for (int i = 0; i < sourced; i++) {
            graph.append("[s").append(i).append(']');
         }

         graph.append(';');
      }

      int split = 0;
      String format = ",aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo";
      for (int i = 0; i < parts.size(); i++) {
         AudioPart part = parts.get(i);
         if (part.speed() <= 0.0) {
            graph.append("anullsrc=r=48000:cl=stereo,atrim=duration=").append(seconds(Math.max(0.001, part.endSec() - part.startSec())))
               .append(",asetpts=PTS-STARTPTS").append(format).append("[a").append(i).append("];");
            continue;
         }

         graph.append("[s").append(split++).append("]atrim=start=").append(seconds(part.startSec())).append(":end=").append(seconds(Math.max(part.startSec() + 0.001, part.endSec())))
            .append(",asetpts=PTS-STARTPTS");
         // atempo takes 0.5..100 per step: chain steps for slower speeds (0.25 = 0.5 x 0.5).
         double speed = Math.max(0.125, part.speed());
         while (speed < 0.5 - 1e-6) {
            graph.append(",atempo=0.5");
            speed /= 0.5;
         }

         if (Math.abs(speed - 1.0) > 1e-3) {
            graph.append(",atempo=").append(String.format(Locale.ROOT, "%.4f", speed));
         }

         graph.append(format).append("[a").append(i).append("];");
      }

      for (int i = 0; i < parts.size(); i++) {
         graph.append("[a").append(i).append(']');
      }

      graph.append("concat=n=").append(parts.size()).append(":v=0:a=1,apad[a]");
      Files.deleteIfExists(output);
      List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y",
         "-i", video.toString(), "-i", source.toString(), "-filter_complex", graph.toString(),
         "-map", "0:v", "-map", "[a]", "-c:v", "copy", "-c:a", "aac", "-b:a", "160k", "-ar", "48000", "-shortest"));
      String type = extension(output);
      if (type.equals("mp4") || type.equals("mov")) {
         cmd.addAll(List.of("-movflags", "+faststart"));
         if (hevc) {
            cmd.addAll(List.of("-tag:v", "hvc1"));
         }
      }

      cmd.add(output.toString());
      Path script = output.resolveSibling("." + output.getFileName() + ".graph.txt");
      try {
         if (!run(graphInFile(cmd, script), 600L) || !Files.isRegularFile(output)) {
            throw new IOException("FFmpeg could not add the sound to the export");
         }
      } finally {
         Files.deleteIfExists(script);
      }

      return true;
   }

   /** True when the file has an audio stream. */
   public static boolean hasAudio(String ffmpeg, Path video) throws IOException, InterruptedException {
      if (!Files.isRegularFile(video)) {
         return false;
      }

      Process process = new ProcessBuilder(ffmpeg, "-hide_banner", "-nostdin", "-i", video.toString())
         .redirectErrorStream(true)
         .start();
      String output = new String(process.getInputStream().readAllBytes());
      process.waitFor(20L, TimeUnit.SECONDS);
      return output.contains("Audio:");
   }

   /** Saves one small frame of a video as a PNG (160 px wide) for the clip list; tries the start if {@code atSec} is past the end. */
   public static boolean thumbnail(String ffmpeg, Path video, double atSec, Path output) throws IOException, InterruptedException {
      Files.createDirectories(output.getParent());
      for (double at : atSec > 0.0 ? new double[]{atSec, 0.0} : new double[]{0.0}) {
         Files.deleteIfExists(output);
         List<String> cmd = List.of(ffmpeg, "-hide_banner", "-loglevel", "error", "-nostdin", "-y", "-ss", seconds(at), "-i", video.toString(),
            "-frames:v", "1", "-vf", "scale=160:90:force_original_aspect_ratio=increase,crop=160:90", output.toString());
         if (run(cmd, 30L) && Files.isRegularFile(output) && Files.size(output) > 0L) {
            return true;
         }
      }

      return false;
   }

   private static boolean run(List<String> command, long timeoutSeconds) throws IOException, InterruptedException {
      Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
      // Trims, 9:16 copies and Discord shrinks run on the CPU, often while you play: keep them behind the game.
      ProcessPriority.lower(process);
      if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
         process.destroyForcibly();
         return false;
      }

      return process.exitValue() == 0;
   }

   /**
    * Windows refuses to start a program whose command line is longer than 32,767 characters ("CreateProcess error=206").
    * A reel of many clips easily passes that with its filter graph alone, so the graph goes in a file next to
    * {@code script} instead ({@code -filter_complex_script}, which every FFmpeg from 4 to 8 reads). Paths stay single
    * arguments, so spaces, quotes and accents in them are fine. Throws a plain message if the rest is still too long.
    */
   public static List<String> graphInFile(List<String> command, Path script) throws IOException {
      List<String> out = new ArrayList<>(command);
      int at = out.indexOf("-filter_complex");
      if (at >= 0 && at + 1 < out.size()) {
         Files.writeString(script, out.get(at + 1), java.nio.charset.StandardCharsets.UTF_8);
         out.set(at, "-filter_complex_script");
         out.set(at + 1, script.toString());
      }

      if (commandLength(out) > MAX_COMMAND) {
         throw new IOException("too many clips for one video (" + commandLength(out) + " characters, Windows allows " + MAX_COMMAND
            + "). Pick fewer clips with How many");
      }

      return out;
   }

   /** Windows' limit on a whole command line, less a little room for quotes. */
   public static final int MAX_COMMAND = 32_000;

   /** About how long the command line is on Windows: each argument, quoted if it has a space, plus a space between. */
   public static int commandLength(List<String> command) {
      int length = 0;
      for (String arg : command) {
         length += arg.length() + 1 + (arg.isEmpty() || arg.indexOf(' ') >= 0 || arg.indexOf('\t') >= 0 ? 2 : 0);
      }

      return length;
   }

   private static String seconds(double value) {
      return String.format(Locale.ROOT, "%.3f", Math.max(0.0, value));
   }
}
