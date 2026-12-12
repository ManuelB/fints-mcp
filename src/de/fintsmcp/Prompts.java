package de.fintsmcp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import de.willuhn.logging.Logger;

/**
 * Rückfragen der Bank an den Menschen (TAN, Empfängerprüfung, Auswahl, PIN).
 * Der HBCI-Thread blockiert in ask(), bis über MCP bzw. den lokalen Endpunkt
 * eine Antwort kommt oder die Wartezeit abläuft.
 */
final class Prompts
{
  static final class Prompt
  {
    final String id = UUID.randomUUID().toString().substring(0, 8);
    final String type;            // tan | phototan | qrtan | chiptan | vop | choice | pin | login
    final String text;
    String passport;
    String konto;
    List<String> options;
    String payload;               // z.B. Flickercode
    byte[] image;
    String mime;
    Path imageFile;
    final CompletableFuture<String> answer = new CompletableFuture<>();

    Prompt(String type, String text)
    {
      this.type = type;
      this.text = text;
    }

    Map<String, Object> toMap()
    {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("prompt_id", id);
      m.put("type", type);
      m.put("text", text);
      if (konto != null) m.put("konto", konto);
      if (passport != null) m.put("passport", passport);
      if (options != null) m.put("options", options);
      if (payload != null) m.put("payload", payload);
      if (imageFile != null) m.put("image_file", imageFile.toString());
      m.put("how_to_answer", howTo());
      return m;
    }

    private String howTo()
    {
      switch (type)
      {
        case "pin":
          return "Die PIN darf nicht über den Chat laufen. Der Nutzer muss im Terminal `bin/fints-mcp pin` ausführen; "
               + "danach get_status aufrufen.";
        case "login":
          return "Den Nutzer fragen, dann answer_prompt mit value=<Benutzerkennung>. Möchte er sie nicht im Chat nennen: "
               + "im Terminal `bin/fints-mcp tan`, danach get_status aufrufen. Niemals die PIN erfragen.";
        case "vop":
          return "Dem Nutzer das Ergebnis der Empfängerprüfung zeigen und ausdrücklich fragen. "
               + "Dann answer_prompt mit approve=true oder approve=false.";
        case "choice":
          return "Den Nutzer wählen lassen, dann answer_prompt mit value=<ID vor dem Doppelpunkt>.";
        default:
          return "Dem Nutzer den Text (und ggf. das Bild unter image_file) zeigen, TAN erfragen, "
               + "dann answer_prompt mit value=<TAN>. Alternativ im Terminal: `bin/fints-mcp tan`.";
      }
    }
  }

  private static volatile Prompt current;

  private Prompts() {}

  static Prompt current()
  {
    return current;
  }

  /**
   * Stellt die Rückfrage und wartet auf die Antwort.
   * @return die Antwort oder null bei Zeitüberschreitung bzw. Abbruch.
   */
  static String ask(Prompt p)
  {
    if (p.image != null)
    {
      try
      {
        String ext = p.mime != null && p.mime.contains("gif") ? ".gif" : p.mime != null && p.mime.contains("jp") ? ".jpg" : ".png";
        Path dir = Paths.get(System.getProperty("java.io.tmpdir"), "fints-mcp-" + System.getProperty("user.name"));
        Files.createDirectories(dir);
        try { Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------")); } catch (Exception e) { /* egal */ }
        p.imageFile = dir.resolve("tan-" + p.id + ext);
        Files.write(p.imageFile, p.image);
      }
      catch (Exception e)
      {
        Logger.error("fints-mcp: unable to write tan image", e);
      }
    }

    current = p;
    Logger.info("fints-mcp: waiting for user input [" + p.type + "]: " + p.text);
    try
    {
      return p.answer.get(Config.promptTimeout(), TimeUnit.SECONDS);
    }
    catch (TimeoutException e)
    {
      Logger.warn("fints-mcp: no answer within " + Config.promptTimeout() + "s - giving up");
      Jobs.log("Keine Antwort auf Rückfrage (" + p.type + ") innerhalb von " + Config.promptTimeout() + " Sekunden");
      return null;
    }
    catch (Exception e)
    {
      return null;
    }
    finally
    {
      current = null;
      if (p.imageFile != null)
      {
        try { Files.deleteIfExists(p.imageFile); } catch (Exception e) { /* egal */ }
      }
    }
  }

  /** Beantwortet die offene Rückfrage. */
  static void answer(String id, String value) throws Exception
  {
    Prompt p = current;
    if (p == null)
      throw new IllegalStateException("Es ist keine Rückfrage offen");
    if (id != null && !id.isEmpty() && !id.equals(p.id))
      throw new IllegalStateException("Die Rückfrage " + id + " ist nicht mehr offen (aktuell: " + p.id + ")");
    p.answer.complete(value);
  }

  /** Bricht die offene Rückfrage ab. */
  static void cancel()
  {
    Prompt p = current;
    if (p != null)
      p.answer.cancel(true);
  }
}
