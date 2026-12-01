package fr.fastedit.clipboard;

import org.powernukkitx.blockentity.BlockEntity;
import org.powernukkitx.blockentity.BlockEntityBanner;
import org.powernukkitx.level.Level;
import org.powernukkitx.level.format.IChunk;
import org.powernukkitx.math.Vector3;
import org.powernukkitx.nbt.tag.CompoundTag;
import org.powernukkitx.utils.DyeColor;

import java.util.Locale;

/**
 * Restores block entities that a paste writes only as block states. FastEdit
 * edits chunks directly, so blocks such as banners would otherwise have no
 * block entity, and Bedrock does not draw a banner without one.
 */
public final class BlockEntities {

    private BlockEntities() {}

    /** Creates banner block entities for a pasted clipboard; returns how many were made. Main thread only. */
    public static int placeBanners(Level level, Clipboard clip, int anchorX, int anchorY, int anchorZ) {
        if (!clip.hasBanners()) return 0;
        var off = clip.offset();
        int[] made = {0};
        clip.forEachBanner((x, y, z, color) -> {
            int wx = anchorX + x - off.x();
            int wy = anchorY + y - off.y();
            int wz = anchorZ + z - off.z();
            if (!level.isYInRange(wy)) return;
            String id = level.getBlock(wx, wy, wz).getId();
            if (!id.endsWith("standing_banner") && !id.endsWith("wall_banner")) return;
            IChunk chunk = level.getChunk(wx >> 4, wz >> 4, true);
            if (chunk == null) return;
            BlockEntity existing = level.getBlockEntity(new Vector3(wx, wy, wz));
            if (existing != null) existing.close();
            DyeColor dye = dye(color);
            CompoundTag nbt = new CompoundTag()
                .putString("id", BlockEntity.BANNER)
                .putInt("x", wx).putInt("y", wy).putInt("z", wz)
                .putInt("Base", dye.getDyeData())
                .putInt("Type", 0);
            BlockEntity created = BlockEntity.createBlockEntity(BlockEntity.BANNER, chunk, nbt);
            if (created instanceof BlockEntityBanner banner) {
                banner.setBaseColor(dye);
                banner.spawnToAll();
                made[0]++;
            }
        });
        return made[0];
    }

    private static DyeColor dye(String javaColor) {
        try {
            return DyeColor.valueOf(javaColor.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return DyeColor.WHITE;
        }
    }
}
