package fr.fastedit.command;

import org.powernukkitx.Player;
import org.powernukkitx.Server;
import org.powernukkitx.level.Level;
import fr.fastedit.edit.EditEngine;
import fr.fastedit.edit.UndoBuffer;
import fr.fastedit.session.Session;

import java.util.List;

public class RedoCommand extends FeCommand {
    public RedoCommand() { super("redo", "Redo the last undone edit (whole structure).");
        params(num("times", true));
    }

    @Override
    protected boolean run(Player p, Session session, String[] args) {
        int times = args.length > 0 ? Math.max(1, Integer.parseInt(args[0])) : 1;
        long total = 0;
        // Collect every requested step first, newest first, so the replay keeps
        // their order (separate async replays could land out of order).
        java.util.Map<String, List<UndoBuffer.Entry>> byLevel = new java.util.LinkedHashMap<>();
        for (int i = 0; i < times; i++) {
            List<UndoBuffer.Entry> group = session.undo().popRedoGroup();
            if (group.isEmpty()) break;
            for (UndoBuffer.Entry e : group) {
                byLevel.computeIfAbsent(e.levelName(), k -> new java.util.ArrayList<>()).add(e);
                total += e.count();
            }
        }
        for (var entry : byLevel.entrySet()) {
            Level level = Server.getInstance().getLevelByName(entry.getKey());
            if (level == null) continue;
            EditEngine.get().replayStreaming(level, entry.getValue(), true,
                n -> p.sendMessage("§dFastEdit §7| done: §f" + n + "§7 blocks."),
                t -> p.sendMessage("§c[FastEdit] " + describe(t)));
        }
        p.sendMessage("§dFastEdit §7| redoing §f" + total + "§7 blocks…");
        return true;
    }
}
