package fr.fastedit.clipboard;

import org.powernukkitx.block.Block;
import org.powernukkitx.block.BlockEntityHolder;
import org.powernukkitx.block.BlockFlowerPot;
import org.powernukkitx.blockentity.BlockEntity;
import org.powernukkitx.blockentity.BlockEntityBanner;
import org.powernukkitx.blockentity.BlockEntitySign;
import org.powernukkitx.inventory.InventoryHolder;
import org.powernukkitx.item.Item;
import org.powernukkitx.level.Level;
import org.powernukkitx.nbt.tag.CompoundTag;
import org.powernukkitx.network.protocol.types.BannerPattern;
import org.powernukkitx.network.protocol.types.BannerPatternType;
import org.powernukkitx.utils.DyeColor;

import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Restores block entities after a paste. FastEdit writes block states straight
 * into chunks, so blocks that Bedrock only draws or fills through a block entity
 * (banners, beds, signs, pots, chests, lecterns, shelves, ...) came out blank.
 *
 * <p>Every pasted cell whose Bedrock block is a {@link BlockEntityHolder} gets
 * its block entity. Data Java keeps in the block id (banner and bed colours, the
 * plant in a pot) or in its block entity (banner patterns, sign text, container
 * items) is carried over where Bedrock has an equivalent.</p>
 */
public final class BlockEntities {

    private static final String[] COLORS = {
        "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
        "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"
    };
    private static final Pattern JSON_TEXT = Pattern.compile("\"text\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");

    private BlockEntities() {}

    /**
     * Stores the region's skull block entities in the clipboard as Bedrock NBT, so that
     * //copy and //cut keep player-head data such as PlayerHeads skins. Other block
     * entities are left as before. Returns how many were stored. Main thread only.
     */
    public static int copySkulls(Level level, fr.fastedit.math.Region r, Clipboard clip) {
        int copied = 0;
        for (int cx = r.min().x() >> 4; cx <= r.max().x() >> 4; cx++) {
            for (int cz = r.min().z() >> 4; cz <= r.max().z() >> 4; cz++) {
                if (!level.isChunkLoaded(cx, cz)) continue;
                for (BlockEntity be : level.getChunkBlockEntities(cx, cz).values()) {
                    if (!(be instanceof org.powernukkitx.blockentity.BlockEntitySkull) || be.closed) continue;
                    int x = be.getFloorX() - r.min().x(), y = be.getFloorY() - r.min().y(), z = be.getFloorZ() - r.min().z();
                    if (x < 0 || y < 0 || z < 0 || x >= r.width() || y >= r.height() || z >= r.length()) continue;
                    be.saveNBT();
                    clip.setBlockEntity(x, y, z, Clipboard.BlockEntityData.bedrock(be.getNbt().copy()));
                    copied++;
                }
            }
        }
        return copied;
    }

    /** Creates block entities for a pasted clipboard; returns how many were made. Main thread only. */
    public static int place(Level level, Clipboard clip, int anchorX, int anchorY, int anchorZ, boolean keepExisting) {
        if (!clip.hasBlockEntities()) return 0;
        var off = clip.offset();
        int[] made = {0};
        clip.forEachBlockEntity((x, y, z, data) -> {
            int wx = anchorX + x - off.x();
            int wy = anchorY + y - off.y();
            int wz = anchorZ + z - off.z();
            if (!level.isYInRange(wy)) return;
            try {
                if (restore(level.getBlock(wx, wy, wz), data, keepExisting)) made[0]++;
            } catch (Throwable ignored) {
                // One odd block entity must not stop the rest.
            }
        });
        return made[0];
    }

    private static boolean restore(Block block, Clipboard.BlockEntityData data, boolean keepExisting) {
        if (data.bedrock() != null) return restoreBedrock(block, data.bedrock(), keepExisting);
        if (!(block instanceof BlockEntityHolder<?> holder)) return false;
        String javaId = data.javaId().startsWith("minecraft:") ? data.javaId().substring(10) : data.javaId();
        RawNbt.Map nbt = data.data();

        BlockEntity existing = holder.getBlockEntity();
        // -onlyair skips cells that already had a block, so their block entity is not ours to replace.
        if (existing != null && keepExisting) return false;
        if (existing != null) existing.close();

        CompoundTag initial = new CompoundTag();
        String color = colorPrefix(javaId);
        if (javaId.endsWith("_bed") && color != null) {
            initial.putByte("color", DyeColor.valueOf(color.toUpperCase(Locale.ROOT)).getWoolData());
        }
        BlockEntity created = holder.createBlockEntity(initial);
        if (created == null) return false;

        if (created instanceof BlockEntityBanner banner) {
            banner.setBaseColor(color != null ? dye(color) : DyeColor.WHITE);
            for (Object o : list(nbt.get("patterns"))) {
                if (!(o instanceof RawNbt.Map p)) continue;
                BannerPatternType type = patternType(p.getString("pattern"));
                if (type != null) banner.addPattern(new BannerPattern(type, dye(p.getString("color"))));
            }
        } else if (created instanceof BlockEntitySign sign) {
            sign.setText(true, lines(nbt.getCompound("front_text")));
            sign.setText(false, lines(nbt.getCompound("back_text")));
        } else if (created instanceof InventoryHolder container) {
            for (Object o : list(nbt.get("Items"))) {
                if (!(o instanceof RawNbt.Map item)) continue;
                Item converted = item(item);
                if (converted == null) continue;
                int slot = item.getInt("Slot");
                if (slot >= 0 && slot < container.getInventory().getSize()) {
                    container.getInventory().setItem(slot, converted);
                }
            }
        }

        if (block instanceof BlockFlowerPot pot && javaId.startsWith("potted_")) {
            Item plant = Item.get("minecraft:" + javaId.substring("potted_".length()));
            if (plant != null && !plant.isNull()) pot.setFlower(plant);
        }

        if (created instanceof org.powernukkitx.blockentity.BlockEntitySpawnable spawnable) spawnable.spawnToAll();
        return true;
    }

    /** Writes an already-Bedrock block-entity tag (e.g. converted by Chunker) at the block's position. */
    private static boolean restoreBedrock(Block block, CompoundTag source, boolean keepExisting) {
        String id = source.getString("id");
        if (id == null || id.isEmpty()) return false;
        BlockEntity existing = block.getLevel().getBlockEntity(block);
        if (existing != null && keepExisting) return false;
        if (existing != null) existing.close();
        CompoundTag tag = source.copy();
        tag.putInt("x", block.getFloorX()).putInt("y", block.getFloorY()).putInt("z", block.getFloorZ());
        // Paired chests store their partner absolutely; keep the same relative offset.
        if (tag.contains("pairx") && tag.contains("pairz")) {
            tag.putInt("pairx", block.getFloorX() + tag.getInt("pairx") - source.getInt("x"));
            tag.putInt("pairz", block.getFloorZ() + tag.getInt("pairz") - source.getInt("z"));
        }
        var chunk = block.getLevel().getChunk(block.getFloorX() >> 4, block.getFloorZ() >> 4, true);
        if (chunk == null) return false;
        BlockEntity created = BlockEntity.createBlockEntity(id, chunk, tag);
        if (created == null) return false;
        if (created instanceof org.powernukkitx.blockentity.BlockEntitySpawnable spawnable) spawnable.spawnToAll();
        return true;
    }

    /** Spawns the clipboard's Bedrock entities; returns how many were made. Main thread only. */
    public static int placeEntities(Level level, Clipboard clip, int anchorX, int anchorY, int anchorZ) {
        if (clip.entities().isEmpty()) return 0;
        var off = clip.offset();
        int made = 0;
        for (CompoundTag source : clip.entities()) {
            try {
                String id = source.getString("identifier");
                if (id == null || id.isEmpty()) continue;
                var pos = source.getList("Pos", org.powernukkitx.nbt.tag.FloatTag.class);
                double px = pos.get(0).data + anchorX - off.x();
                double py = pos.get(1).data + anchorY - off.y();
                double pz = pos.get(2).data + anchorZ - off.z();
                if (!level.isYInRange((int) Math.floor(py))) continue;
                CompoundTag tag = source.copy();
                tag.remove("UniqueID");
                tag.putList("Pos", new org.powernukkitx.nbt.tag.ListTag<org.powernukkitx.nbt.tag.FloatTag>()
                    .add(new org.powernukkitx.nbt.tag.FloatTag((float) px))
                    .add(new org.powernukkitx.nbt.tag.FloatTag((float) py))
                    .add(new org.powernukkitx.nbt.tag.FloatTag((float) pz)));
                var chunk = level.getChunk((int) Math.floor(px) >> 4, (int) Math.floor(pz) >> 4, true);
                if (chunk == null) continue;
                var entity = org.powernukkitx.entity.Entity.createEntity(id, chunk, tag);
                if (entity != null) {
                    entity.spawnToAll();
                    made++;
                }
            } catch (Throwable ignored) {
                // Skip entities PNX cannot build.
            }
        }
        return made;
    }

    private static String colorPrefix(String javaId) {
        String best = null;
        for (String c : COLORS) {
            // light_gray / light_blue must win over a bare "gray" / "blue" match.
            if (javaId.startsWith(c + "_") && (best == null || c.length() > best.length())) best = c;
        }
        return best;
    }

    private static DyeColor dye(String javaColor) {
        try {
            return DyeColor.valueOf(javaColor.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return DyeColor.WHITE;
        }
    }

    private static BannerPatternType patternType(String javaPattern) {
        String id = javaPattern.startsWith("minecraft:") ? javaPattern.substring(10) : javaPattern;
        try {
            return BannerPatternType.valueOf(id.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static List<?> list(Object o) {
        return o instanceof List<?> l ? l : List.of();
    }

    /** Java sign text: messages as JSON text components, quoted strings or plain strings. */
    private static String[] lines(RawNbt.Map text) {
        List<?> messages = list(text.get("messages"));
        String[] out = new String[4];
        for (int i = 0; i < 4; i++) {
            Object m = i < messages.size() ? messages.get(i) : "";
            out[i] = plain(m);
        }
        return out;
    }

    private static String plain(Object message) {
        if (message instanceof RawNbt.Map map) return map.getString("text");
        String s = message instanceof String str ? str.trim() : "";
        if (s.startsWith("{")) {
            StringBuilder sb = new StringBuilder();
            Matcher m = JSON_TEXT.matcher(s);
            while (m.find()) sb.append(m.group(1).replace("\\\"", "\"").replace("\\\\", "\\"));
            return sb.toString();
        }
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1).replace("\\\"", "\"");
        }
        return s;
    }

    private static Item item(RawNbt.Map javaItem) {
        String id = javaItem.getString("id");
        if (id.isEmpty()) return null;
        int count = javaItem.has("count") ? javaItem.getInt("count") : javaItem.getInt("Count");
        Item item = Item.get(id.contains(":") ? id : "minecraft:" + id);
        if (item == null || item.isNull()) return null;
        item.setCount(Math.max(1, count));
        return item;
    }
}
