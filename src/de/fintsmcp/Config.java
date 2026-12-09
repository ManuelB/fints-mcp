package de.fintsmcp;

import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;

/**
 * Konfiguration des MCP-Servers. Liegt bewusst außerhalb von ~/.jameica,
 * damit die Hibiscus-Daten unverändert bleiben.
 */
final class Config
{
  static final Path FILE = Paths.get(System.getProperty("fintsmcp.config",
      System.getProperty("user.home") + "/.config/fints-mcp/config.properties"));

  private static final Properties props = new Properties();

  private Config() {}

  static synchronized void load() throws Exception
  {
    props.clear();
    if (Files.exists(FILE))
    {
      try (InputStream is = Files.newInputStream(FILE))
      {
        props.load(is);
      }
    }

    boolean changed = false;
    changed |= def("bind", "127.0.0.1");
    changed |= def("port", "8642");
    changed |= def("transfer.max_amount", "1000.00");
    changed |= def("transfer.daily_max", "2500.00");
    changed |= def("transfer.allowed_ibans", "");
    changed |= def("prompt.timeout_seconds", "300");
    if (props.getProperty("token", "").isEmpty())
    {
      byte[] b = new byte[32];
      new SecureRandom().nextBytes(b);
      StringBuilder sb = new StringBuilder();
      for (byte x : b)
        sb.append(String.format("%02x", x));
      props.setProperty("token", sb.toString());
      changed = true;
    }

    if (changed)
    {
      Files.createDirectories(FILE.getParent());
      try (OutputStream os = Files.newOutputStream(FILE))
      {
        props.store(os, "fints-mcp - das Token schuetzt den Zugriff auf das Bankkonto");
      }
    }
    try
    {
      Files.setPosixFilePermissions(FILE, PosixFilePermissions.fromString("rw-------"));
    }
    catch (UnsupportedOperationException e)
    {
      // kein POSIX-Dateisystem
    }
  }

  private static boolean def(String key, String value)
  {
    if (props.getProperty(key) != null)
      return false;
    props.setProperty(key, value);
    return true;
  }

  static String bind()           { return props.getProperty("bind").trim(); }
  static int port()              { return Integer.parseInt(props.getProperty("port").trim()); }
  static String token()          { return props.getProperty("token").trim(); }
  static int promptTimeout()     { return Integer.parseInt(props.getProperty("prompt.timeout_seconds").trim()); }
  static BigDecimal maxAmount()  { return new BigDecimal(props.getProperty("transfer.max_amount").trim()); }
  static BigDecimal dailyMax()   { return new BigDecimal(props.getProperty("transfer.daily_max").trim()); }
  static boolean devTools()      { return Boolean.parseBoolean(props.getProperty("dev.tools", "false").trim()); }

  /** Erlaubte Empfänger-IBANs. Leer bedeutet: keine Einschränkung. */
  static Set<String> allowedIbans()
  {
    Set<String> result = new HashSet<>();
    for (String s : props.getProperty("transfer.allowed_ibans", "").split("[,;]"))
    {
      String iban = s.replaceAll("\\s", "").toUpperCase();
      if (!iban.isEmpty())
        result.add(iban);
    }
    return result;
  }
}
