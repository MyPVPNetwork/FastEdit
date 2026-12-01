package fr.fastedit.clipboard;

import org.powernukkitx.block.BlockState;
import fr.fastedit.block.Blocks;
import fr.fastedit.math.Region;
import fr.fastedit.math.Vec3;

import java.util.HashMap;
import java.util.Map;

public class Clipboard {

    private final int width, height, length;
    private final BlockState[] data;
    private final Map<Integer, String> originals = new HashMap<>();
    /** Sparse layer-1 (waterlog) states, only for the few cells that need it. */
    private final Map<Integer, BlockState> liquid = new HashMap<>();
    /**
     * Cells that need a block entity on Bedrock, with the Java block id and the
     * Java block-entity data (may be empty). Bedrock keeps banner and bed colours,
     * sign text, pot plants and container items in block entities, which a
     * direct chunk write does not create.
     */
    private final Map<Integer, BlockEntityData> blockEntities = new HashMap<>();

    /**
     * Java ID and Java block-entity data (converted on paste), or a ready Bedrock
     * block-entity tag (written as-is on paste). Exactly one of data / bedrock is used.
     */
    public record BlockEntityData(String javaId, RawNbt.Map data, org.powernukkitx.nbt.tag.CompoundTag bedrock) {
        public BlockEntityData(String javaId, RawNbt.Map data) { this(javaId, data, null); }
        public static BlockEntityData bedrock(org.powernukkitx.nbt.tag.CompoundTag tag) {
            return new BlockEntityData("", new RawNbt.Map(), tag);
        }
    }

    /** Bedrock entity tags (paintings, armor stands, ...) with Pos relative to the clipboard's min corner. */
    private final java.util.List<org.powernukkitx.nbt.tag.CompoundTag> entities = new java.util.ArrayList<>();
    public void addEntity(org.powernukkitx.nbt.tag.CompoundTag tag) { entities.add(tag); }
    public java.util.List<org.powernukkitx.nbt.tag.CompoundTag> entities() { return entities; }
    private Vec3 offset;

    public Clipboard(int width, int height, int length) {
        this.width = width;
        this.height = height;
        this.length = length;
        this.data = new BlockState[width * height * length];
    }

    public static Clipboard ofRegion(Region region) {
        return new Clipboard(region.width(), region.height(), region.length());
    }

    public int width()  { return width; }
    public int height() { return height; }
    public int length() { return length; }
    public Vec3 offset() { return offset == null ? new Vec3(0, 0, 0) : offset; }
    public void setOffset(Vec3 o) { this.offset = o; }

    public BlockState get(int x, int y, int z) { return data[index(x, y, z)]; }
    public void set(int x, int y, int z, BlockState state) { data[index(x, y, z)] = state; }

    public void setOriginal(int x, int y, int z, String javaId) {
        if (javaId == null) originals.remove(index(x, y, z));
        else originals.put(index(x, y, z), javaId);
    }

    public String original(int x, int y, int z) { return originals.get(index(x, y, z)); }
    public int unknownCount() { return originals.size(); }

    public void setLiquid(int x, int y, int z, BlockState s) {
        if (s == null) liquid.remove(index(x, y, z));
        else liquid.put(index(x, y, z), s);
    }
    public BlockState liquid(int x, int y, int z) { return liquid.get(index(x, y, z)); }

    public void setBlockEntity(int x, int y, int z, BlockEntityData data) {
        if (data == null) blockEntities.remove(index(x, y, z));
        else blockEntities.put(index(x, y, z), data);
    }
    public BlockEntityData blockEntity(int x, int y, int z) { return blockEntities.get(index(x, y, z)); }
    public boolean hasBlockEntities() { return !blockEntities.isEmpty(); }

    /** Visits every cell that needs a block entity, with its clipboard coordinates. */
    public void forEachBlockEntity(BlockEntityVisitor visitor) {
        for (Map.Entry<Integer, BlockEntityData> e : blockEntities.entrySet()) {
            int i = e.getKey();
            int x = i % width;
            int z = (i / width) % length;
            int y = i / (width * length);
            visitor.visit(x, y, z, e.getValue());
        }
    }

    public interface BlockEntityVisitor { void visit(int x, int y, int z, BlockEntityData data); }

    public BlockState getOrAir(int x, int y, int z) {
        BlockState s = get(x, y, z);
        return s == null ? Blocks.air() : s;
    }

    private int index(int x, int y, int z) {
        return (y * length + z) * width + x;
    }

    public Clipboard rotated90() {
        Clipboard rotated = new Clipboard(length, height, width);
        for (int y = 0; y < height; y++)
            for (int z = 0; z < length; z++)
                for (int x = 0; x < width; x++) {
                    rotated.set(length - 1 - z, y, x, get(x, y, z));
                    String orig = original(x, y, z);
                    if (orig != null) rotated.setOriginal(length - 1 - z, y, x, orig);
                    BlockEntityData be = blockEntity(x, y, z);
                    if (be != null) rotated.setBlockEntity(length - 1 - z, y, x, be);
                }
        Vec3 off = offset();
        rotated.setOffset(new Vec3(length - 1 - off.z(), off.y(), off.x()));
        return rotated;
    }

    public Clipboard flipped(char axis) {
        Clipboard out = new Clipboard(width, height, length);
        for (int y = 0; y < height; y++)
            for (int z = 0; z < length; z++)
                for (int x = 0; x < width; x++) {
                    int nx = axis == 'x' ? width - 1 - x : x;
                    int ny = axis == 'y' ? height - 1 - y : y;
                    int nz = axis == 'z' ? length - 1 - z : z;
                    out.set(nx, ny, nz, get(x, y, z));
                    String orig = original(x, y, z);
                    if (orig != null) out.setOriginal(nx, ny, nz, orig);
                    BlockEntityData be = blockEntity(x, y, z);
                    if (be != null) out.setBlockEntity(nx, ny, nz, be);
                }
        Vec3 off = offset();
        int ox = axis == 'x' ? width  - 1 - off.x() : off.x();
        int oy = axis == 'y' ? height - 1 - off.y() : off.y();
        int oz = axis == 'z' ? length - 1 - off.z() : off.z();
        out.setOffset(new Vec3(ox, oy, oz));
        return out;
    }
}
