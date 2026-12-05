package dev.advancedbulkstorage.storage;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.DigestOutputStream;
import java.util.HexFormat;
import net.minecraft.nbt.*;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.neoforge.server.ServerLifecycleHooks;

/** Small inventories travel inline. Large, immutable item definitions are addressed in the owning world. */
public final class CellContentsStream {
    private static final int WIRE_BYTES = 8192;
    private static final int INLINE_HEAP = 32768;
    static final String REFERENCE = "abs_snapshot";
    private static final Cache<CustomData, byte[]> INLINE = CacheBuilder.newBuilder()
            .weakKeys().maximumWeight(8 * 1024 * 1024).weigher((CustomData k, byte[] v) -> v.length + 64).build();
    private static final java.util.Map<MinecraftServer, Store> WORLDS = new java.util.WeakHashMap<>();
    public static final StreamCodec<ByteBuf, CustomData> CODEC = ByteBufCodecs.byteArray(WIRE_BYTES)
            .map(CellContentsStream::decode, CellContentsStream::encode);

    private CellContentsStream() {}

    // Required NeoForge channel: peers must agree on the representation before exchanging stacks.
    private enum SnapshotProtocol implements net.minecraft.network.protocol.common.custom.CustomPacketPayload {
        INSTANCE;
        static final Type<SnapshotProtocol> TYPE = new Type<>(dev.advancedbulkstorage.BulkStorageMod.id("cell_snapshots"));
        public Type<SnapshotProtocol> type() { return TYPE; }
    }

    public static void registerProtocol(net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent event) {
        event.registrar("1").playToClient(SnapshotProtocol.TYPE, StreamCodec.unit(SnapshotProtocol.INSTANCE), (payload, context) -> {});
    }

    private static synchronized Store store(MinecraftServer server) {
        return WORLDS.computeIfAbsent(server, s -> new Store(s.getWorldPath(LevelResource.ROOT)
                .resolve("data/advanced_bulk_storage/snapshots")));
    }

    @SuppressWarnings("deprecation")
    private static byte[] encode(CustomData data) {
        var cached = INLINE.getIfPresent(data);
        if (cached != null) return cached;
        try {
            var tag = data.getUnsafe();
            var server = ServerLifecycleHooks.getCurrentServer();
            Store world = server == null ? null : store(server);
            if (world != null) {
                var previous = world.encoded.getIfPresent(data);
                if (previous != null) return previous;
            }
            long heapSize = tag.sizeInBytes();
            if (tag.contains(REFERENCE) || heapSize >= 0 && heapSize < INLINE_HEAP) {
                var bytes = compress(tag);
                if (bytes.length <= WIRE_BYTES) {
                    // Use the receiver's actual accounting rules, independently of the size estimate.
                    try {
                        unpack(bytes);
                        INLINE.put(data, bytes);
                        return bytes;
                    } catch (NbtAccounterException tooLarge) { /* Use a world-backed snapshot. */ }
                }
            }
            if (tag.contains(REFERENCE) || world == null) throw new EncoderException("Invalid or unavailable bulk inventory snapshot");
            return world.encode(data);
        } catch (IOException e) { throw new EncoderException("Cannot encode bulk inventory", e); }
    }

    private static CompoundTag unpack(byte[] bytes) throws IOException {
        return NbtIo.readCompressed(new ByteArrayInputStream(bytes), NbtAccounter.create(INLINE_HEAP));
    }

    private static CustomData decode(byte[] bytes) {
        try {
            var data = unpack(bytes);
            var server = ServerLifecycleHooks.getCurrentServer();
            if (server != null && data.contains(REFERENCE)) return store(server).restore(data);
            var result = CustomData.of(data);
            if (data.contains(REFERENCE)) INLINE.put(result, bytes);
            return result;
        } catch (IOException | IllegalArgumentException e) { throw new DecoderException("Cannot resolve bulk inventory snapshot", e); }
    }

    private static byte[] compress(CompoundTag tag) throws IOException {
        var out = new ByteArrayOutputStream();
        NbtIo.writeCompressed(tag, out);
        return out.toByteArray();
    }

    private static final class Store {
        private final Path directory;
        private volatile javax.crypto.spec.SecretKeySpec signingKey;
        private final Cache<CompoundTag, CustomData> restored = CacheBuilder.newBuilder().weakValues().maximumSize(256).build();
        private final Cache<CustomData, byte[]> encoded = CacheBuilder.newBuilder().weakKeys()
                .maximumWeight(8 * 1024 * 1024).weigher((CustomData k, byte[] v) -> v.length + 64).build();

        Store(Path directory) { this.directory = directory; }

        @SuppressWarnings("deprecation")
        byte[] encode(CustomData contents) throws IOException {
            var cached = encoded.getIfPresent(contents);
            if (cached != null) return cached;
            // CustomData is immutable. Copy only the compound/list shells whose fields we remove.
            var original = contents.getUnsafe();
            var root = new CompoundTag();
            for (String field : original.getAllKeys()) root.put(field, original.get(field));
            var marker = new CompoundTag();
            var quantities = new CompoundTag();
            split(root, quantities, "items", "amount");
            split(root, quantities, "pools", "units");
            marker.putString(REFERENCE, save(root));
            marker.putInt("type_count", root.getList("items", Tag.TAG_COMPOUND).size() + root.getList("pools", Tag.TAG_COMPOUND).size());
            marker.putInt("pool_count", root.getList("pools", Tag.TAG_COMPOUND).size());
            // Fill repeated counts cheaply even on dense disks.
            var runs = quantityRuns(quantities);
            var counts = compress(runs);
            if (counts.length <= 4096 && runs.sizeInBytes() < INLINE_HEAP / 2 && fits(counts)) {
                marker.putByteArray("counts", counts);
            } else {
                var pages = new CompoundTag();
                for (String name : new String[]{"items", "pools"}) {
                    var values = quantities.getList(name, Tag.TAG_COMPOUND);
                    var refs = new ListTag();
                    for (int i = 0; i < values.size();) {
                        var slice = new ListTag();
                        int end = Math.min(i + 256, values.size());
                        while (i < end) slice.add(values.get(i++));
                        var page = new CompoundTag();
                        page.put("values", slice);
                        refs.add(StringTag.valueOf(save(page)));
                    }
                    pages.put(name, refs);
                }
                marker.put("pages", pages);
            }
            var summary = samples(original);
            marker.putByteArray("proof", signature(marker));
            marker.put("sample", summary);
            byte[] bytes = compress(marker);
            while (bytes.length > WIRE_BYTES || !fits(bytes)) {
                if (summary.isEmpty()) throw new IOException("Bulk snapshot metadata exceeded its wire budget");
                int target = summary.size() / 2;
                while (summary.size() > target) summary.remove(summary.size() - 1);
                bytes = compress(marker);
            }
            restored.put(marker, contents);
            encoded.put(contents, bytes);
            return bytes;
        }

        private record Sample(java.math.BigInteger amount, int order, CompoundTag row, boolean pool) {}

        private static ListTag samples(CompoundTag original) {
            var order = java.util.Comparator.comparing(Sample::amount).reversed().thenComparingInt(Sample::order);
            int limit = BulkInventoryPreview.MAX_ENTRIES, ordinal = 0;
            var best = new java.util.PriorityQueue<Sample>(limit, order.reversed());
            for (String list : new String[]{"items", "pools"}) {
                boolean pool = list.equals("pools");
                var rows = original.getList(list, Tag.TAG_COMPOUND);
                for (int i = 0; i < rows.size(); i++, ordinal++) {
                    var row = rows.getCompound(i);
                    var amount = StockAmount.read(row, pool ? "units" : "amount", true);
                    if (amount == null || (best.size() == limit && amount.compareTo(best.element().amount()) <= 0)) continue;
                    if (best.size() == limit) best.remove();
                    best.add(new Sample(amount, ordinal, row, pool));
                }
            }
            var output = new ListTag();
            for (var entry : best.stream().sorted(order).toList()) {
                String name = entry.pool() ? "base" : "key", quantity = entry.pool() ? "units" : "amount";
                var key = entry.row().getCompound(name);
                var amount = entry.row().get(quantity);
                if (amount.sizeInBytes() > 1024 || key.getString("id").isEmpty()) continue;
                var compact = new CompoundTag();
                if (key.sizeInBytes() > 1024 || key.sizeInBytes() < 0) {
                    var icon = new CompoundTag();
                    icon.putString("id", key.getString("id"));
                    compact.put(name, icon);
                } else compact.put(name, key);
                compact.put(quantity, amount);
                var sample = new CompoundTag();
                sample.put("row", compact);
                sample.putBoolean("pool", entry.pool());
                output.add(sample);
            }
            return output;
        }

        private static CompoundTag quantityRuns(CompoundTag quantities) {
            var output = new CompoundTag();
            for (String name : new String[]{"items", "pools"}) {
                var runs = new ListTag();
                var values = quantities.getList(name, Tag.TAG_COMPOUND);
                for (int i = 0; i < values.size();) {
                    var value = values.getCompound(i++);
                    int length = 1;
                    while (i < values.size() && values.getCompound(i).equals(value)) {
                        i++;
                        length++;
                    }
                    var run = value.copy();
                    run.putInt("length", length);
                    runs.add(run);
                }
                output.put(name, runs);
            }
            return output;
        }

        private boolean fits(byte[] bytes) throws IOException {
            try { unpack(bytes); return true; }
            catch (NbtAccounterException e) { return false; }
        }

        private void split(CompoundTag root, CompoundTag counts, String name, String field) {
            var rows = root.getList(name, Tag.TAG_COMPOUND);
            var stripped = new ListTag();
            var values = new ListTag();
            for (int i = 0; i < rows.size(); i++) {
                var original = rows.getCompound(i);
                var row = new CompoundTag();
                for (String key : original.getAllKeys()) if (!key.equals(field)) row.put(key, original.get(key));
                stripped.add(row);
                var entry = new CompoundTag();
                var value = original.get(field);
                if (value != null) entry.put(field, value);
                values.add(entry);
            }
            if (!rows.isEmpty()) root.put(name, stripped);
            counts.put(name, values);
        }

        CustomData restore(CompoundTag marker) throws IOException {
            var known = restored.getIfPresent(marker);
            if (known != null) return known;
            if (!MessageDigest.isEqual(signature(marker), marker.getByteArray("proof")))
                throw new IOException("Bulk inventory reference does not belong to this world");
            var root = load(marker.getString(REFERENCE));
            var counts = marker.contains("counts") ? unpack(marker.getByteArray("counts")) : new CompoundTag();
            for (String name : new String[]{"items", "pools"}) {
                var rows = root.getList(name, Tag.TAG_COMPOUND);
                var values = new ListTag();
                if (marker.contains("counts")) {
                    for (var tag : counts.getList(name, Tag.TAG_COMPOUND)) {
                        var run = (CompoundTag) tag;
                        int length = run.getInt("length");
                        if (length <= 0 || length > rows.size() - values.size()) throw new IOException("Invalid bulk count run");
                        for (int j = 0; j < length; j++) values.add(run);
                    }
                } else if (marker.contains("pages")) {
                    var refs = marker.getCompound("pages").getList(name, Tag.TAG_STRING);
                    if (refs.size() != (rows.size() + 255) / 256) throw new IOException("Bulk snapshot page count mismatch");
                    for (int i = 0; i < refs.size(); i++) {
                        var slice = load(refs.getString(i)).getList("values", Tag.TAG_COMPOUND);
                        if (slice.size() != Math.min(256, rows.size() - values.size())) throw new IOException("Invalid bulk snapshot page");
                        values.addAll(slice);
                    }
                }
                if (rows.size() != values.size()) throw new IOException("Bulk snapshot row count mismatch");
                String field = name.equals("items") ? "amount" : "units";
                for (int i = 0; i < rows.size(); i++) {
                    var value = values.getCompound(i).get(field);
                    if (value != null) rows.getCompound(i).put(field, value);
                }
            }
            var result = CustomData.of(root);
            restored.put(marker, result);
            return result;
        }

        // Sign only authoritative fields, in a fixed order independent of NBT map iteration.
        private byte[] signature(CompoundTag marker) throws IOException {
            try {
                var mac = javax.crypto.Mac.getInstance("HmacSHA256");
                mac.init(key());
                var fields = new ByteArrayOutputStream();
                try (var out = new DataOutputStream(fields)) {
                    out.writeUTF(marker.getString(REFERENCE));
                    byte[] counts = marker.getByteArray("counts");
                    out.writeInt(counts.length);
                    out.write(counts);
                    for (String name : new String[]{"items", "pools"}) {
                        var pages = marker.getCompound("pages").getList(name, Tag.TAG_STRING);
                        out.writeInt(pages.size());
                        for (int i = 0; i < pages.size(); i++) out.writeUTF(pages.getString(i));
                    }
                }
                return mac.doFinal(fields.toByteArray());
            } catch (java.security.GeneralSecurityException e) { throw new IOException(e); }
        }

        private synchronized javax.crypto.spec.SecretKeySpec key() throws IOException {
            if (signingKey == null) {
                Files.createDirectories(directory);
                Path file = directory.resolve("world.key");
                if (!Files.exists(file)) {
                    byte[] secret = new byte[32];
                    new java.security.SecureRandom().nextBytes(secret);
                    Path temp = Files.createTempFile(directory, "key-", ".tmp");
                    try {
                        Files.write(temp, secret);
                        Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE);
                    } finally { Files.deleteIfExists(temp); }
                }
                byte[] secret = Files.readAllBytes(file);
                if (secret.length != 32) throw new IOException("Invalid bulk snapshot signing key");
                signingKey = new javax.crypto.spec.SecretKeySpec(secret, "HmacSHA256");
            }
            return signingKey;
        }

        private CompoundTag load(String id) throws IOException {
            if (!id.matches("[0-9a-f]{64}")) throw new IOException("Invalid bulk snapshot identifier");
            // This reads only immutable files previously written by this server.
            return NbtIo.readCompressed(directory.resolve(id + ".nbt"), NbtAccounter.unlimitedHeap());
        }

        private String save(CompoundTag tag) throws IOException {
            MessageDigest digest;
            try { digest = MessageDigest.getInstance("SHA-256"); }
            catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
            try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
                NbtIo.write(tag, out);
            }
            String id = HexFormat.of().formatHex(digest.digest());
            Path dest = directory.resolve(id + ".nbt");
            if (!Files.isRegularFile(dest)) {
                Files.createDirectories(directory);
                Path temp = Files.createTempFile(directory, "snapshot-", ".tmp");
                try {
                    NbtIo.writeCompressed(tag, temp);
                    try { Files.move(temp, dest, StandardCopyOption.ATOMIC_MOVE); }
                    catch (FileAlreadyExistsException concurrentWrite) { /* Identical content already installed. */ }
                } finally { Files.deleteIfExists(temp); }
            }
            return id;
        }
    }
}
