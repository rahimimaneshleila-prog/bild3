package ir.sazeh;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.*;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraftforge.event.entity.living.LivingEvent;
import net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import net.minecraftforge.registries.RegistryObject;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.RegisterCommandsEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;

import java.io.*;
import java.nio.file.Files;
import java.util.*;
import java.util.function.Supplier;

@Mod(SazehMod.ID)
public class SazehMod {
    public static final String ID = "sazeh";
    static final DeferredRegister<Block> BLOCKS = DeferredRegister.create(ForgeRegistries.BLOCKS, ID);
    static final DeferredRegister<Item> ITEMS = DeferredRegister.create(ForgeRegistries.ITEMS, ID);
    static final RegistryObject<Block> LIFT = BLOCKS.register("lift",
            () -> new Block(BlockBehaviour.Properties.copy(Blocks.IRON_BLOCK).lightLevel(s -> 14)));
    static final RegistryObject<Item> LIFT_ITEM = ITEMS.register("lift", () -> new BlockItem(LIFT.get(), new Item.Properties()));
    static final Set<UUID> SNEAKING = new HashSet<>();
    public static final SimpleChannel NET = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(ID, "main"), () -> "1", "1"::equals, "1"::equals);

    /** client -> server. type = -1 means a file from config/sazeh */
    public record Action(String op, int type, String name, int w, int d, int floors, int opt, BlockPos a, BlockPos b) {
        void write(FriendlyByteBuf f) {
            f.writeUtf(op); f.writeInt(type); f.writeUtf(name); f.writeInt(w); f.writeInt(d); f.writeInt(floors); f.writeInt(opt);
            f.writeBlockPos(a); f.writeBlockPos(b);
        }
        static Action read(FriendlyByteBuf f) {
            return new Action(f.readUtf(), f.readInt(), f.readUtf(), f.readInt(), f.readInt(), f.readInt(), f.readInt(), f.readBlockPos(), f.readBlockPos());
        }
    }
    /** server -> client. op = "open" (file list) or "file" (structure bytes) */
    public record Reply(String op, String text, byte[] data) {
        void write(FriendlyByteBuf f) { f.writeUtf(op); f.writeUtf(text); f.writeByteArray(data); }
        static Reply read(FriendlyByteBuf f) { return new Reply(f.readUtf(), f.readUtf(), f.readByteArray()); }
    }

    public static class Plan {
        public int w, h, d, base;
        public final Long2ObjectOpenHashMap<BlockState> map = new Long2ObjectOpenHashMap<>();
        public static long key(int x, int y, int z) { return x | (long) z << 20 | (long) y << 40; }
        public static int x(long k) { return (int) (k & 0xFFFFF); }
        public static int z(long k) { return (int) (k >> 20 & 0xFFFFF); }
        public static int y(long k) { return (int) (k >> 40); }
    }

    public static Plan generate(int type, int w, int d, int floors, int opt) {
        return generate(type, w, d, floors, opt, 0, 0, Integer.MAX_VALUE, Integer.MAX_VALUE);
    }

    /** blocks of one window; w, d and h always describe the whole structure */
    public static Plan generate(int type, int w, int d, int floors, int opt, int x0, int z0, int x1, int z1) {
        Gen g = Gen.make(type, w, d, floors, opt, x0, z0, x1, z1);
        Plan p = new Plan();
        p.w = g.w; p.h = g.h; p.d = g.d; p.base = g.base;
        if (type / 10 == 15 || type / 10 == 16) p.h = g.base + 80;
        Map<String, BlockState> cache = new HashMap<>();
        g.map.forEach((k, v) -> p.map.put((long) k, cache.computeIfAbsent(v, SazehMod::parse)));
        return p;
    }

    static BlockState parse(String s) {
        int i = s.indexOf('[');
        Block b = BuiltInRegistries.BLOCK.get(new ResourceLocation(i < 0 ? s : s.substring(0, i)));
        BlockState state = b.defaultBlockState();
        if (i < 0) return state;
        Direction dir = s.contains("south") ? Direction.SOUTH : s.contains("north") ? Direction.NORTH
                : s.contains("east") ? Direction.EAST : Direction.WEST;
        if (b instanceof DoorBlock) return state.setValue(DoorBlock.FACING, Direction.byName(s.substring(s.indexOf("facing=") + 7, s.indexOf(','))))
                .setValue(DoorBlock.HALF, s.contains("half=upper") ? DoubleBlockHalf.UPPER : DoubleBlockHalf.LOWER);
        if (b instanceof StairBlock) return state.setValue(StairBlock.FACING, dir);
        if (b instanceof LadderBlock) return state.setValue(LadderBlock.FACING, dir);
        if (b instanceof RedstoneLampBlock) return state.setValue(RedstoneLampBlock.LIT, true);
        return state;
    }

    /** vanilla structure block format */
    public static Plan load(byte[] bytes) throws IOException {
        CompoundTag t = NbtIo.readCompressed(new ByteArrayInputStream(bytes));
        ListTag size = t.getList("size", Tag.TAG_INT), pal = t.getList("palette", Tag.TAG_COMPOUND);
        List<BlockState> states = new ArrayList<>();
        for (int i = 0; i < pal.size(); i++) states.add(NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), pal.getCompound(i)));
        Plan p = new Plan();
        p.w = size.getInt(0); p.h = size.getInt(1); p.d = size.getInt(2);
        ListTag blocks = t.getList("blocks", Tag.TAG_COMPOUND);
        for (int i = 0; i < blocks.size(); i++) {
            CompoundTag b = blocks.getCompound(i);
            ListTag pos = b.getList("pos", Tag.TAG_INT);
            p.map.put(Plan.key(pos.getInt(0), pos.getInt(1), pos.getInt(2)), states.get(b.getInt("state")));
        }
        return p;
    }

    static final int TILE = 64, UNDO_LIMIT = 3_000_000;

    /** a running build, demolish or undo, processed tile by tile, a little every tick */
    static class Job {
        ServerLevel level; UUID owner; Plan plan; Action spec; BlockPos origin; int w, h, d;
        int tx, tz, i, top; boolean loaded, restoring, noUndo;
        Deque<Map.Entry<BlockPos, BlockState>> undo = new ArrayDeque<>();
    }
    static final Deque<Job> JOBS = new ArrayDeque<>();
    static final Map<UUID, Job> LAST = new HashMap<>();

    public SazehMod() {
        NET.registerMessage(0, Action.class, Action::write, Action::read, SazehMod::onAction);
        NET.registerMessage(1, Reply.class, Reply::write, Reply::read, SazehMod::onReply);
        MinecraftForge.EVENT_BUS.addListener(SazehMod::commands);
        MinecraftForge.EVENT_BUS.addListener(SazehMod::tick);
        BLOCKS.register(FMLJavaModLoadingContext.get().getModEventBus());
        ITEMS.register(FMLJavaModLoadingContext.get().getModEventBus());
        MinecraftForge.EVENT_BUS.addListener(SazehMod::jump);
        MinecraftForge.EVENT_BUS.addListener(SazehMod::sneak);
        folder().mkdirs();
    }

    static void jump(LivingEvent.LivingJumpEvent e) {
        if (e.getEntity() instanceof ServerPlayer p) ride(p, 1);
    }

    static void sneak(TickEvent.PlayerTickEvent e) {
        if (e.phase != TickEvent.Phase.END || !(e.player instanceof ServerPlayer p)) return;
        if (!p.isShiftKeyDown()) SNEAKING.remove(p.getUUID());
        else if (SNEAKING.add(p.getUUID())) ride(p, -1);
    }

    /** standing on a lift pad: jump goes to the next pad above, sneak to the next below */
    static void ride(ServerPlayer p, int dir) {
        ServerLevel level = p.serverLevel();
        BlockPos pad = BlockPos.containing(p.getX(), p.getY() - 0.5, p.getZ());
        if (!level.getBlockState(pad).is(LIFT.get())) return;
        for (int i = 3; i <= 64; i++) {
            BlockPos to = pad.above(i * dir);
            if (level.getBlockState(to).is(LIFT.get()) && level.getBlockState(to.above()).isAir() && level.getBlockState(to.above(2)).isAir()) {
                p.teleportTo(p.getX(), to.getY() + 1, p.getZ());
                return;
            }
        }
    }

    static File folder() { return FMLPaths.CONFIGDIR.get().resolve("sazeh").toFile(); }

    static void commands(RegisterCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("bild").requires(s -> s.hasPermission(2)).executes(c -> {
            sendList(c.getSource().getPlayerOrException());
            return 1;
        }).then(Commands.literal("stop").executes(c -> {
            JOBS.clear();
            c.getSource().sendSuccess(() -> Component.literal("ساخت متوقف شد"), true);
            return 1;
        })));
    }

    static void send(ServerPlayer p, Reply r) { NET.send(PacketDistributor.PLAYER.with(() -> p), r); }

    static void sendList(ServerPlayer p) {
        String[] names = folder().list((dir, n) -> n.endsWith(".nbt"));
        if (names != null) Arrays.sort(names);
        send(p, new Reply("open", names == null ? "" : String.join("\n", names), new byte[0]));
    }

    static void onReply(Reply r, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> ClientSide.reply(r)));
        ctx.get().setPacketHandled(true);
    }

    static void onAction(Action a, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            ServerPlayer p = ctx.get().getSender();
            if (p == null || !p.hasPermissions(2)) return;
            try { handle(p, a); }
            catch (Exception ex) { say(p, "خطا: " + ex.getMessage()); }
        });
        ctx.get().setPacketHandled(true);
    }

    static void say(ServerPlayer p, String s) { p.sendSystemMessage(Component.literal(s)); }

    static File file(String name) throws IOException {
        File f = new File(folder(), name);
        if (!f.getCanonicalFile().getParentFile().equals(folder().getCanonicalFile()) || !f.isFile())
            throw new IOException("فایل پیدا نشد");
        return f;
    }

    static void handle(ServerPlayer p, Action a) throws IOException {
        if (a.op.equals("load")) {
            byte[] data = Files.readAllBytes(file(a.name).toPath());
            if (data.length > 1_000_000) { say(p, "این فایل برای پیش‌نمایش خیلی بزرگ است"); return; }
            send(p, new Reply("file", a.name, data));
            return;
        }
        Job j = new Job();
        j.level = p.serverLevel(); j.owner = p.getUUID();
        if (a.op.equals("undo")) {
            Job last = LAST.remove(p.getUUID());
            if (last == null || JOBS.contains(last)) { say(p, "چیزی برای برگشت آماده نیست"); if (last != null) LAST.put(p.getUUID(), last); return; }
            j.level = last.level; j.undo = last.undo; j.restoring = true;
        } else if (a.op.equals("build")) {
            if (a.type < 0) j.plan = load(Files.readAllBytes(file(a.name).toPath()));
            else j.spec = a;
            Plan size = a.type < 0 ? j.plan : generate(a.type, a.w, a.d, a.floors, a.opt, 0, 0, 0, 0);
            j.origin = a.a; j.w = size.w; j.h = size.h; j.d = size.d;
            if (j.origin.getY() < j.level.getMinBuildHeight() || j.origin.getY() + j.h > j.level.getMaxBuildHeight()) {
                say(p, "ارتفاع از محدوده دنیا بیرون می‌زند؛ طبقات را کم کنید یا ارتفاع محل را تغییر دهید");
                return;
            }
        } else {
            BlockPos min = new BlockPos(Math.min(a.a.getX(), a.b.getX()), Math.min(a.a.getY(), a.b.getY()), Math.min(a.a.getZ(), a.b.getZ()));
            j.origin = min;
            j.w = Math.abs(a.a.getX() - a.b.getX()) + 1;
            j.h = Math.abs(a.a.getY() - a.b.getY()) + 1;
            j.d = Math.abs(a.a.getZ() - a.b.getZ()) + 1;
            long volume = (long) j.w * j.h * j.d;
            if (a.op.equals("copy")) { copy(p, j, volume); return; }
            if (!a.op.equals("demolish") || volume > 100_000_000) { say(p, "محدوده خیلی بزرگ است"); return; }
            j.plan = new Plan();
        }
        JOBS.add(j);
        LAST.put(p.getUUID(), j);
        say(p, "شروع شد...");
    }

    static void copy(ServerPlayer p, Job j, long volume) throws IOException {
        if (volume > 1_000_000) { say(p, "برای کپی حداکثر یک میلیون بلاک"); return; }
        ListTag blocks = new ListTag(), pal = new ListTag();
        Map<BlockState, Integer> ids = new HashMap<>();
        for (int y = 0; y < j.h; y++) for (int z = 0; z < j.d; z++) for (int x = 0; x < j.w; x++) {
            BlockState s = j.level.getBlockState(j.origin.offset(x, y, z));
            if (s.isAir()) continue;
            int id = ids.computeIfAbsent(s, k -> { pal.add(NbtUtils.writeBlockState(k)); return pal.size() - 1; });
            CompoundTag b = new CompoundTag();
            b.put("pos", ints(x, y, z));
            b.putInt("state", id);
            blocks.add(b);
        }
        CompoundTag t = new CompoundTag();
        t.put("size", ints(j.w, j.h, j.d));
        t.put("palette", pal);
        t.put("blocks", blocks);
        String name = "copy-" + System.currentTimeMillis() + ".nbt";
        NbtIo.writeCompressed(t, new File(folder(), name));
        say(p, "کپی ذخیره شد: " + name);
        sendList(p);
    }

    static ListTag ints(int... v) {
        ListTag l = new ListTag();
        for (int i : v) l.add(IntTag.valueOf(i));
        return l;
    }

    static void tick(TickEvent.ServerTickEvent e) {
        if (e.phase != TickEvent.Phase.END || JOBS.isEmpty()) return;
        Job j = JOBS.peek();
        int changed = 0, seen = 0;
        if (j.restoring) {
            while (!j.undo.isEmpty() && changed++ < 8000) {
                Map.Entry<BlockPos, BlockState> u = j.undo.pollLast();
                j.level.setBlock(u.getKey(), u.getValue(), 2);
            }
            if (j.undo.isEmpty()) done(j);
            return;
        }
        int tw = Math.min(TILE, j.w - j.tx), td = Math.min(TILE, j.d - j.tz);
        if (!j.loaded) { load(j, tw, td); return; }
        int base = j.plan.base;
        long total = (long) tw * td * j.top;
        while (j.i < total && changed < 8000 && seen++ < 120000) {
            int i = j.i++;
            int x = j.tx + i % tw, z = j.tz + i % (tw * td) / tw, y = i / (tw * td);
            BlockState s = j.plan.map.get(Plan.key(x, y, z));
            if (s == null) {
                if (y < base) continue; // keep the ground below the structure
                s = Blocks.AIR.defaultBlockState();
            }
            BlockPos pos = j.origin.offset(x, y, z);
            BlockState old = j.level.getBlockState(pos);
            if (s.getBlock() instanceof IronBarsBlock) s = Block.updateFromNeighbourShapes(s, j.level, pos);
            if (old == s) continue;
            if (!j.noUndo) {
                j.undo.add(Map.entry(pos, old));
                if (j.undo.size() > UNDO_LIMIT) { j.noUndo = true; j.undo.clear(); }
            }
            j.level.setBlock(pos, s, 2);
            changed++;
        }
        if (j.i < total) return;
        j.loaded = false; j.i = 0;
        if (j.spec != null) j.plan = null;
        j.tx += TILE;
        if (j.tx >= j.w) {
            j.tx = 0; j.tz += TILE;
            ServerPlayer p = j.level.getServer().getPlayerList().getPlayer(j.owner);
            if (p != null) p.displayClientMessage(Component.literal("پیشرفت: " + Math.min(100, j.tz * 100 / j.d) + "٪"), true);
            if (j.tz >= j.d) done(j);
        }
    }

    /** generate the next tile and find how high it has to be cleared */
    static void load(Job j, int tw, int td) {
        if (j.spec != null) {
            Action a = j.spec;
            j.plan = generate(a.type, a.w, a.d, a.floors, a.opt, j.tx, j.tz, j.tx + tw, j.tz + td);
        }
        int top = j.plan.base + 1;
        for (long k : j.plan.map.keySet()) top = Math.max(top, Plan.y(k) + 1);
        for (int x = 0; x < tw; x += 1) for (int z = 0; z < td; z += 1) {
            int surface = j.level.getChunk(j.origin.offset(j.tx + x, 0, j.tz + z))
                    .getHeight(Heightmap.Types.WORLD_SURFACE, j.origin.getX() + j.tx + x, j.origin.getZ() + j.tz + z) + 1;
            top = Math.max(top, surface - j.origin.getY());
        }
        j.top = Math.min(top, j.h);
        j.loaded = true;
    }

    static void done(Job j) {
        JOBS.poll();
        ServerPlayer p = j.level.getServer().getPlayerList().getPlayer(j.owner);
        if (p != null) say(p, j.noUndo && !j.restoring ? "تمام شد (این سازه برای برگشت خیلی بزرگ بود)" : "تمام شد");
    }
}
