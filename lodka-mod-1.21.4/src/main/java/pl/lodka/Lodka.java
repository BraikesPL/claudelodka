package pl.lodka;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.util.math.MatrixStack;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class Lodka implements ClientModInitializer {
    record Point(double x, double y, double z, double speed) {}

    static final int MAX_TICKS = 3 * 60 * 20; // 3 minuty
    static boolean idle, autoShift = true;
    static final int LAPS = 3;
    static int progress, shiftTimer;
    static int recTicks, sneakTicks, sneakCooldown;
    static String trigger = "otrzymałeś";

    static final List<Point> path = new ArrayList<>();
    static boolean recording, playing, openMenu;
    static int index, stuck, reverse;
    static double lookahead = 2.0;
    static float lastYaw;
    static String status = "Gotowy";
    static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("lodka_trasa.txt");

    @Override
    public void onInitializeClient() {
        KeyBinding rec = key("Nagrywaj", GLFW.GLFW_KEY_F8);
        KeyBinding end = key("Zakończ nagrywanie", GLFW.GLFW_KEY_F9);
        KeyBinding play = key("Odtwarzaj", GLFW.GLFW_KEY_F6);
        KeyBinding stop = key("Stop", GLFW.GLFW_KEY_F7);
        load();

        ClientCommandRegistrationCallback.EVENT.register((d, access) ->
            d.register(ClientCommandManager.literal("lodka").executes(c -> { openMenu = true; return 1; })
                .then(ClientCommandManager.literal("tekst")
                    .then(ClientCommandManager.argument("fraza", StringArgumentType.greedyString()).executes(c -> {
                        trigger = StringArgumentType.getString(c, "fraza").toLowerCase();
                        say(MinecraftClient.getInstance(), "Shift po komunikacie: " + trigger);
                        return 1;
                    })))));

        // komunikat z serwera (czat lub pasek nad ekwipunkiem) -> Shift
        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> {
            if (playing && sneakCooldown == 0 && msg.getString().toLowerCase().contains(trigger)) {
                sneakTicks = 4;
                sneakCooldown = 40;
            }
        });
        HudRenderCallback.EVENT.register((c, tick) -> hud(c));
        WorldRenderEvents.AFTER_TRANSLUCENT.register(ctx -> line(ctx.matrixStack(), ctx.consumers() == null ? null
                : ctx.consumers().getBuffer(RenderLayer.getLines()), ctx.camera().getPos()));

        ClientTickEvents.START_CLIENT_TICK.register(mc -> {
            while (rec.wasPressed()) startRecording(mc);
            while (end.wasPressed()) stopRecording(mc);
            while (play.wasPressed()) startPlaying(mc);
            while (stop.wasPressed()) stopPlaying(mc, "Zatrzymano");
            if (openMenu) { openMenu = false; mc.setScreen(new Menu()); }
            if (mc.player == null || mc.world == null) {
                if (playing) stopPlaying(mc, "Zatrzymano");
                recording = false;
                return;
            }
            if (sneakCooldown > 0) sneakCooldown--;
            if (sneakTicks > 0) mc.options.sneakKey.setPressed(--sneakTicks > 0);
            if (recording) record(mc);
            if (playing) drive(mc);
        });
    }

    static KeyBinding key(String name, int code) {
        return KeyBindingHelper.registerKeyBinding(new KeyBinding(name, InputUtil.Type.KEYSYM, code, "Łódka"));
    }

    static AbstractBoatEntity boat(MinecraftClient mc) {
        return mc.player != null && mc.player.getVehicle() instanceof AbstractBoatEntity b ? b : null;
    }

    static void say(MinecraftClient mc, String msg) {
        status = msg;
        if (mc.player != null) mc.player.sendMessage(Text.literal("§a[Łódka] §f" + msg), true);
    }

    static void startRecording(MinecraftClient mc) {
        if (boat(mc) == null) { say(mc, "Najpierw wsiądź do łódki"); return; }
        if (playing) stopPlaying(mc, "Zatrzymano");
        path.clear();
        recTicks = 0;
        recording = true;
        say(mc, "Nagrywanie...");
    }

    static void stopRecording(MinecraftClient mc) {
        if (!recording) return;
        recording = false;
        save();
        say(mc, "Zapisano punktów: " + path.size());
    }

    static void record(MinecraftClient mc) {
        AbstractBoatEntity b = boat(mc);
        if (b == null) { stopRecording(mc); return; }
        if (++recTicks >= MAX_TICKS) { stopRecording(mc); return; }
        Point last = path.isEmpty() ? null : path.get(path.size() - 1);
        if (last == null || Math.hypot(b.getX() - last.x, b.getZ() - last.z) > 0.3)
            path.add(new Point(b.getX(), b.getY(), b.getZ(), b.getVelocity().horizontalLength()));
    }

    static void startPlaying(MinecraftClient mc) {
        AbstractBoatEntity b = boat(mc);
        if (b == null) { say(mc, "Najpierw wsiądź do łódki"); return; }
        if (recording) stopRecording(mc);
        if (path.size() < 5) { say(mc, "Brak nagranej trasy"); return; }
        index = nearest(b); progress = 0; shiftTimer = 0; stuck = 0; reverse = 0; idle = false;
        lastYaw = b.getYaw();
        playing = true;
        say(mc, "Odtwarzanie");
    }

    static void stopPlaying(MinecraftClient mc, String msg) {
        if (!playing) return;
        playing = false;
        press(mc, false, false, false, false);
        say(mc, msg);
    }

    static void press(MinecraftClient mc, boolean fwd, boolean back, boolean left, boolean right) {
        mc.options.forwardKey.setPressed(fwd);
        mc.options.backKey.setPressed(back);
        mc.options.leftKey.setPressed(left);
        mc.options.rightKey.setPressed(right);
    }

    static double dist(AbstractBoatEntity b, int i) {
        return Math.hypot(path.get(i).x - b.getX(), path.get(i).z - b.getZ());
    }

    static double heading(int i) {
        Point a = path.get(i % path.size()), b = path.get((i + 6) % path.size());
        return Math.toDegrees(Math.atan2(-(b.x - a.x), b.z - a.z));
    }

    // na lodzie trzeba zwolnić dużo przed zakrętem
    static double cornerLimit(double speed) {
        double now = heading(index), turn = 0;
        int ahead = (int) ((6 + speed * 25) / 0.6);
        for (int i = 3; i <= ahead; i += 3)
            turn = Math.max(turn, Math.abs(MathHelper.wrapDegrees(heading(index + i) - now)));
        return turn > 70 ? 0.35 : turn > 40 ? 0.55 : turn > 20 ? 0.8 : 10;
    }

    static int nearest(AbstractBoatEntity b) {
        double yaw = Math.toRadians(b.getYaw()), bestScore = Double.MAX_VALUE;
        int best = 0;
        for (int i = 0; i < path.size() - 1; i++) {
            Point a = path.get(i), n = path.get(i + 1);
            double dx = n.x - a.x, dz = n.z - a.z, len = Math.max(0.001, Math.hypot(dx, dz));
            double forward = (-Math.sin(yaw) * dx + Math.cos(yaw) * dz) / len; // 1 = w tę samą stronę
            double score = dist(b, i) + (1 - forward) * 3;
            if (score < bestScore) { bestScore = score; best = i; }
        }
        return best;
    }

    static void drive(MinecraftClient mc) {
        AbstractBoatEntity b = boat(mc);
        if (b == null) {
            if (!idle) { press(mc, false, false, false, false); idle = true; say(mc, "Czekam na łódkę (F7 = stop)"); }
            return;
        }
        if (autoShift && ++shiftTimer >= 15 * 20) { shiftTimer = 0; sneakTicks = 4; }
        if (idle) { idle = false; index = nearest(b); lastYaw = b.getYaw(); }

        // najbliższy punkt: tylko w oknie, żeby nie przeskoczyć na skrzyżowaniu
        int best = index;
        for (int i = index; i < Math.min(path.size(), index + 60); i++)
            if (dist(b, i) < dist(b, best)) best = i;
        progress += best - index;
        // po zderzeniu i wypchnięciu daleko: szukaj najbliższego miejsca na całym szlaku
        if (dist(b, best) > 6) {
            for (int i = 0; i < path.size(); i++)
                if (dist(b, i) + 3 < dist(b, best)) best = i;
        }
        index = best;
        if (index >= path.size() - 3 && dist(b, path.size() - 1) < 3) { progress += path.size() - 1 - index; index = 0; }
        if (progress >= LAPS * (path.size() - 1) - 4) { stopPlaying(mc, "Koniec: " + LAPS + " okrążenia"); return; }

        Vec3d vel = b.getVelocity();
        double speed = vel.horizontalLength();

        // cel przed łódką: im szybciej, tym dalej
        double need = lookahead + speed * 3, sum = 0;
        int t = index;
        while (sum < need) {
            int n = (t + 1) % path.size();
            sum += Math.max(0.3, Math.hypot(path.get(n).x - path.get(t).x, path.get(n).z - path.get(t).z));
            t = n;
        }
        Point target = path.get(t);
        double wanted = Math.min(Math.max(0.25, path.get((index + 5) % path.size()).speed), cornerLimit(speed));

        // korekta poślizgu: kierunek ciągu = prędkość potrzebna minus obecna
        Vec3d to = new Vec3d(target.x - b.getX(), 0, target.z - b.getZ()).normalize();
        Vec3d push = to.multiply(wanted * 2).subtract(vel.x, 0, vel.z);
        float aim = (float) Math.toDegrees(Math.atan2(-push.x, push.z));

        float err = MathHelper.wrapDegrees(aim - b.getYaw());
        float rate = MathHelper.wrapDegrees(b.getYaw() - lastYaw);
        lastYaw = b.getYaw();
        float steer = err - rate - rate * Math.abs(rate) / 2; // hamuje obrót zanim przestrzeli

        boolean fwd = Math.abs(err) < 45 && (speed < wanted || push.x * vel.x + push.z * vel.z < speed * speed * 0.5);
        boolean back = !fwd && speed > wanted + 0.15 && Math.abs(err) < 100;

        // utknięcie na ścianie: chwilę cofnij
        stuck = speed < 0.03 ? stuck + 1 : 0;
        if (stuck > 40) { reverse = 15; stuck = 0; }
        if (reverse > 0) { reverse--; fwd = false; back = true; }

        press(mc, fwd, back, steer < -4, steer > 4);
    }

    static void save() {
        List<String> lines = new ArrayList<>();
        for (Point p : path) lines.add(p.x + ";" + p.y + ";" + p.z + ";" + p.speed);
        try { Files.write(FILE, lines); } catch (Exception e) { status = "Błąd zapisu"; }
    }

    static void load() {
        try {
            if (!Files.exists(FILE)) return;
            for (String line : Files.readAllLines(FILE)) {
                String[] s = line.split(";");
                path.add(new Point(Double.parseDouble(s[0]), Double.parseDouble(s[1]), Double.parseDouble(s[2]), Double.parseDouble(s[3])));
            }
        } catch (Exception e) { path.clear(); }
    }

    static void hud(DrawContext c) {
        MinecraftClient mc = MinecraftClient.getInstance();
        AbstractBoatEntity b = boat(mc);
        if (mc.player == null || mc.options.hudHidden) return;
        int x = c.getScaledWindowWidth() - 112, y = c.getScaledWindowHeight() / 2 - 45;
        c.fill(x, y, x + 106, y + 90, 0xB00B2414);
        c.drawBorder(x, y, 106, 90, 0xFF2ECC71);
        String mode = recording ? String.format("REC %d:%02d / 3:00", recTicks / 1200, recTicks / 20 % 60)
                : playing ? "Okrążenie " + Math.min(LAPS, progress / Math.max(1, path.size() - 1) + 1) + "/" + LAPS : "Łódka";
        c.drawTextWithShadow(mc.textRenderer, mode, x + 6, y + 6, 0xFF2ECC71);
        double kmh = b == null ? 0 : b.getVelocity().horizontalLength() * 72;
        c.drawTextWithShadow(mc.textRenderer, String.format("%.0f km/h", kmh), x + 6, y + 19, 0xFFFFFFFF);
        box(c, mc, "W", x + 43, y + 34, mc.options.forwardKey);
        box(c, mc, "A", x + 22, y + 52, mc.options.leftKey);
        box(c, mc, "S", x + 43, y + 52, mc.options.backKey);
        box(c, mc, "D", x + 64, y + 52, mc.options.rightKey);
        box(c, mc, "Shift", x + 35, y + 70, mc.options.sneakKey);
    }

    static void box(DrawContext c, MinecraftClient mc, String name, int x, int y, KeyBinding key) {
        int w = name.length() > 1 ? 36 : 19;
        c.fill(x, y, x + w, y + 16, key.isPressed() ? 0xFF2ECC71 : 0xFF145A32);
        c.drawTextWithShadow(mc.textRenderer, name, x + 7, y + 4, 0xFFFFFFFF);
    }

    static void line(MatrixStack m, VertexConsumer v, Vec3d cam) {
        if (v == null || m == null || path.size() < 2) return;
        m.push();
        m.translate(-cam.x, -cam.y, -cam.z);
        MatrixStack.Entry e = m.peek();
        for (int i = 1; i < path.size(); i++) {
            Point a = path.get(i - 1), b = path.get(i);
            Vec3d n = new Vec3d(b.x - a.x, b.y - a.y, b.z - a.z).normalize();
            for (int k = -6; k <= 6; k++)
                for (Point p : new Point[]{a, b})
                    v.vertex(e, (float) (p.x - n.z * k * 0.025), (float) p.y + 0.3f, (float) (p.z + n.x * k * 0.025))
                            .color(46, 204, 113, 255).normal(e, (float) n.x, (float) n.y, (float) n.z);
        }
        m.pop();
    }

    static class Menu extends Screen {
        final String[] items = {"Nagrywaj  [F8]", "Zakończ nagrywanie  [F9]", "Odtwarzaj  [F6]", "Stop  [F7]",
                "Wyprzedzenie  -", "Wyprzedzenie  +", "Usuń trasę", "Shift co 15 s: wł/wył"};

        Menu() { super(Text.literal("Łódka")); }

        @Override public boolean shouldPause() { return false; }

        int left() { return width / 2 - 110; }
        int top() { return height / 2 - 116; }

        @Override
        public void render(DrawContext c, int mx, int my, float delta) {
            super.render(c, mx, my, delta);
            int x = left(), y = top();
            c.fill(x, y, x + 220, y + 232, 0xE00B2414);
            c.drawBorder(x, y, 220, 232, 0xFF2ECC71);
            c.drawTextWithShadow(textRenderer, "AutoŁódka", x + 10, y + 8, 0xFF2ECC71);
            c.drawTextWithShadow(textRenderer, status + " | punkty: " + path.size(), x + 10, y + 22, 0xFFFFFFFF);
            for (int i = 0; i < items.length; i++) {
                int by = y + 38 + i * 22;
                boolean over = mx >= x + 8 && mx < x + 212 && my >= by && my < by + 19;
                c.fill(x + 8, by, x + 212, by + 19, over ? 0xFF27AE60 : 0xFF145A32);
                c.drawTextWithShadow(textRenderer, items[i], x + 16, by + 6, 0xFFFFFFFF);
            }
            c.drawTextWithShadow(textRenderer, String.format("%.1f m", lookahead), x + 175, y + 8, 0xFF2ECC71);
        }

        @Override
        public boolean mouseClicked(double mx, double my, int button) {
            int x = left(), y = top();
            for (int i = 0; i < items.length; i++) {
                int by = y + 38 + i * 22;
                if (button != 0 || mx < x + 8 || mx >= x + 212 || my < by || my >= by + 19) continue;
                switch (i) {
                    case 0 -> { MinecraftClient mc = client; close(); startRecording(mc); }
                    case 1 -> stopRecording(client);
                    case 2 -> { MinecraftClient mc = client; close(); startPlaying(mc); }
                    case 3 -> stopPlaying(client, "Zatrzymano");
                    case 4 -> lookahead = Math.max(1, lookahead - 0.5);
                    case 5 -> lookahead = Math.min(8, lookahead + 0.5);
                    case 7 -> { autoShift = !autoShift; status = "Shift co 15 s: " + (autoShift ? "wł" : "wył"); }
                    case 6 -> { stopPlaying(client, "Zatrzymano"); recording = false; path.clear(); save(); status = "Usunięto"; }
                }
                return true;
            }
            return super.mouseClicked(mx, my, button);
        }
    }
}
