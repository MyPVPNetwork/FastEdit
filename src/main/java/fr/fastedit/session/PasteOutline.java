package fr.fastedit.session;

import fr.fastedit.clipboard.Clipboard;
import fr.fastedit.math.Vec3;
import org.powernukkitx.Player;
import org.powernukkitx.Server;
import org.powernukkitx.level.Level;
import org.powernukkitx.math.Vector3;
import org.powernukkitx.network.primitiveshape.BoxShape;
import org.powernukkitx.network.primitiveshape.PrimitiveShapes;
import org.powernukkitx.plugin.Plugin;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Shows where {@code //paste} would put the clipboard: a private cyan box
 * anchored at the player's feet, using the same anchor and offset as
 * {@link fr.fastedit.command.PasteCommand}. It follows the player and is only
 * re-sent when the box actually moves.
 */
public final class PasteOutline {

    private static final int PERIOD_TICKS = 5;
    /** Large builds are hundreds of blocks wide, so allow the box to render far away. */
    private static final float VIEW_DISTANCE = 512.0f;
    private static final Map<UUID, OutlineState> OUTLINES = new HashMap<>();

    private PasteOutline() {}

    public static void boot(Plugin plugin) {
        plugin.getServer().getScheduler()
            .scheduleRepeatingTask(plugin, PasteOutline::tick, PERIOD_TICKS);
    }

    public static void shutdown() {
        for (Player player : Server.getInstance().getOnlinePlayers().values()) {
            remove(player);
        }
        OUTLINES.clear();
    }

    /** Paste box for a clipboard anchored at the given feet position: {min, size}. */
    public static Vec3[] pasteBox(Clipboard clip, int feetX, int feetY, int feetZ) {
        Vec3 off = clip.offset();
        Vec3 min = new Vec3(feetX - off.x(), feetY - off.y(), feetZ - off.z());
        return new Vec3[]{ min, new Vec3(clip.width(), clip.height(), clip.length()) };
    }

    private static void tick() {
        Set<UUID> online = new HashSet<>();
        for (Player player : Server.getInstance().getOnlinePlayers().values()) {
            UUID playerId = player.getUniqueId();
            online.add(playerId);

            Session session = SessionManager.get().ofOrNull(playerId);
            Clipboard clip = session == null ? null : session.clipboard();
            if (clip == null || !session.pasteOutlineVisible()) {
                remove(player);
                continue;
            }

            Level level = player.getLevel();
            Vec3[] box = pasteBox(clip, player.getFloorX(), player.getFloorY(), player.getFloorZ());
            OutlineState current = OUTLINES.get(playerId);
            if (current != null && current.level() == level && current.clip() == clip
                && current.min().equals(box[0]) && current.size().equals(box[1])) {
                continue;
            }

            try {
                BoxShape shape = shape(level, box[0], box[1]);
                int networkId;
                if (current == null || current.level() != level) {
                    if (current != null) remove(player);
                    networkId = shape.showTo(player);
                } else {
                    networkId = current.networkId();
                    shape.updateFor(player, networkId);
                }
                OUTLINES.put(playerId, new OutlineState(networkId, level, clip, box[0], box[1]));
            } catch (Throwable ignored) {
                // A malformed or unsupported primitive must not stop the scheduler.
            }
        }
        OUTLINES.keySet().removeIf(playerId -> !online.contains(playerId));
    }

    private static BoxShape shape(Level level, Vec3 min, Vec3 size) {
        Vector3 center = new Vector3(
            min.x() + size.x() / 2.0,
            min.y() + size.y() / 2.0,
            min.z() + size.z() / 2.0);
        Vector3 bound = new Vector3(size.x(), size.y(), size.z());
        return PrimitiveShapes.box(center, bound)
            .color(64, 220, 255, 255)
            .maxRenderDistance(VIEW_DISTANCE)
            .dimension(level.getDimension());
    }

    private static void remove(Player player) {
        OutlineState state = OUTLINES.remove(player.getUniqueId());
        if (state == null) return;
        try {
            PrimitiveShapes.remove(player, state.networkId());
        } catch (Throwable ignored) {
            // The player may be in the process of disconnecting.
        }
    }

    private record OutlineState(int networkId, Level level, Clipboard clip, Vec3 min, Vec3 size) {}
}
