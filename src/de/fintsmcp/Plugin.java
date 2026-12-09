package de.fintsmcp;

import de.willuhn.jameica.hbci.HBCI;
import de.willuhn.jameica.plugin.AbstractPlugin;
import de.willuhn.jameica.system.Application;
import de.willuhn.logging.Logger;
import de.willuhn.util.ApplicationException;

/**
 * Jameica-Plugin, das Hibiscus per MCP (Streamable HTTP) zugänglich macht.
 * Nur im Server-Modus aktiv; in der GUI bleibt es wirkungslos.
 */
public class Plugin extends AbstractPlugin
{
  private McpServer server;

  @Override
  public void init() throws ApplicationException
  {
    if (!Application.inServerMode())
    {
      Logger.info("fints-mcp: not in server mode - plugin stays inactive");
      return;
    }

    // Dialoge gibt es im Server-Modus nicht: PIN, TAN und Empfängerprüfung
    // laufen über unseren eigenen Callback. Die Einstellung wird nicht
    // gespeichert, die GUI nutzt weiter ihren eigenen Callback.
    Logger.info("fints-mcp: installing hbci callback");
    HBCI hbci = (HBCI) Application.getPluginLoader().getPlugin(HBCI.class);
    hbci.initHBCI(McpCallback.class.getName());
    // Hibiscus schaltet die automatische Statusabfrage bei App-Freigaben ab,
    // weil dort ein Dialog wartet, bis der Nutzer "freigegeben" klickt. Hier
    // gibt es keinen Dialog: ohne die Abfrage fragt HBCI4Java genau einmal nach
    // und bricht mit "3956 - Starke Kundenauthentifizierung noch ausstehend" ab.
    org.kapott.hbci.manager.Feature.PINTAN_DECOUPLED_REFRESH.setEnabled(true);

    try
    {
      Config.load();
      this.server = new McpServer();
      this.server.start();
    }
    catch (Exception e)
    {
      Logger.error("fints-mcp: unable to start mcp server", e);
      throw new ApplicationException("MCP-Server konnte nicht gestartet werden: " + e.getMessage());
    }
  }

  @Override
  public void shutDown()
  {
    if (this.server != null)
      this.server.stop();
  }
}
