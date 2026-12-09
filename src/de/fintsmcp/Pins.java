package de.fintsmcp;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.willuhn.jameica.hbci.Settings;
import de.willuhn.logging.Logger;

/**
 * PINs der Bank-Zugänge. Sie kommen ausschließlich über den lokalen
 * Endpunkt (bin/fints-mcp pin) herein, nie über ein MCP-Tool.
 * Im Speicher gehalten; auf Wunsch zusätzlich im verschlüsselten Hibiscus-Wallet.
 */
final class Pins
{
  private static final String PREFIX = "fintsmcp.pin.";
  private static final Map<String, String> cache = new ConcurrentHashMap<>();

  private Pins() {}

  static String get(String passport)
  {
    String pin = cache.get(passport);
    if (pin != null)
      return pin;
    try
    {
      pin = (String) Settings.getWallet().get(PREFIX + passport);
      if (pin != null && !pin.isEmpty())
      {
        cache.put(passport, pin);
        return pin;
      }
    }
    catch (Exception e)
    {
      Logger.error("fints-mcp: unable to read pin from wallet", e);
    }
    return null;
  }

  static void set(String passport, String pin, boolean save) throws Exception
  {
    cache.put(passport, pin);
    if (save)
      Settings.getWallet().set(PREFIX + passport, pin);
  }

  /** Verwirft eine PIN, die die Bank abgelehnt hat - sonst droht nach 3 Versuchen die Sperre. */
  static void invalidate(String passport)
  {
    Logger.warn("fints-mcp: discarding pin for " + passport);
    cache.remove(passport);
    try
    {
      if (Settings.getWallet().get(PREFIX + passport) != null)
        Settings.getWallet().delete(PREFIX + passport);
    }
    catch (Exception e)
    {
      Logger.error("fints-mcp: unable to delete pin from wallet", e);
    }
  }

  static boolean has(String passport)
  {
    return get(passport) != null;
  }
}
