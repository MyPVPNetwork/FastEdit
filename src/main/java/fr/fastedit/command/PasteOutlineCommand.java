package fr.fastedit.command;

import org.powernukkitx.Player;
import fr.fastedit.session.Session;

public class PasteOutlineCommand extends FeCommand {
    public PasteOutlineCommand() { super("pasteoutline", "Toggle the cyan box showing where //paste will go.");
        params(enm("state", true, "on", "off"));
    }

    @Override
    protected boolean run(Player p, Session session, String[] args) {
        boolean visible;
        if (args.length > 0 && (args[0].equalsIgnoreCase("on") || args[0].equalsIgnoreCase("off"))) {
            visible = args[0].equalsIgnoreCase("on");
        } else {
            visible = !session.pasteOutlineVisible();
        }
        session.setPasteOutlineVisible(visible);
        p.sendMessage("§dFastEdit §7| paste outline " + (visible ? "§aon" : "§coff") + "§7.");
        return true;
    }
}
