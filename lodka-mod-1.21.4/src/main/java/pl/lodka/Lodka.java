package pl.lodka;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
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
    record Point(double x, double z, double speed) {}

    static final List<Point> path = new ArrayList<>();
    static boolean recording, playing, openMenu;
    static int index, stuck, reverse;
    static double lookahead = 3.0;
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
            d.register(ClientCommandManager.literal("lodka").executes(c -> { openMenu = true; return 1; })));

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
        Point last = path.isEmpty() ? null : path.get(path.size() - 1);
        if (last == null || Math.hypot(b.getX() - last.x, b.getZ() - last.z) > 0.3)
            path.add(new Point(b.getX(), b.getZ(), b.getVelocity().horizontalLength()));
    }

    static void startPlaying(MinecraftClient mc) {
        AbstractBoatEntity b = boat(mc);
        if (b == null) { say(mc, "Najpierw wsiądź do łódki"); return; }
        if (recording) stopRecording(mc);
        if (path.size() < 5) { say(mc, "Brak nagranej trasy"); return; }
        index = 0; stuck = 0; reverse = 0;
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

    static void drive(MinecraftClient mc) {
        AbstractBoatEntity b = boat(mc);
        if (b == null) { stopPlaying(mc, "Wysiadłeś z łódki"); return; }

        // najbliższy punkt: tylko w oknie, żeby nie przeskoczyć na skrzyżowaniu
        int best = index;
        for (int i = index; i < Math.min(path.size(), index + 60); i++)
            if (dist(b, i) < dist(b, best)) best = i;
        index = best;
        if (index >= path.size() - 3 && dist(b, path.size() - 1) < 3) { stopPlaying(mc, "Koniec trasy"); return; }

        Vec3d vel = b.getVelocity();
        double speed = vel.horizontalLength();

        // cel przed łódką: im szybciej, tym dalej
        double need = lookahead + speed * 4, sum = 0;
        int t = index;
        while (t < path.size() - 1 && sum < need) {
            sum += Math.hypot(path.get(t + 1).x - path.get(t).x, path.get(t + 1).z - path.get(t).z);
            t++;
        }
        Point target = path.get(t);
        double wanted = Math.max(0.25, path.get(Math.min(path.size() - 1, index + 5)).speed);

        // korekta poślizgu: kierunek ciągu = prędkość potrzebna minus obecna
        Vec3d to = new Vec3d(target.x - b.getX(), 0, target.z - b.getZ()).normalize();
        Vec3d push = to.multiply(wanted * 2).subtract(vel.x, 0, vel.z);
        float aim = (float) Math.toDegrees(Math.atan2(-push.x, push.z));

        float err = MathHelper.wrapDegrees(aim - b.getYaw());
        float rate = MathHelper.wrapDegrees(b.getYaw() - lastYaw);
        lastYaw = b.getYaw();
        float steer = err - rate - rate * Math.abs(rate) / 2; // hamuje obrót zanim przestrzeli

        boolean fwd = Math.abs(err) < 45 && push.length() > 0.08;
        boolean back = Math.abs(err) > 120 && speed > wanted;

        // utknięcie na ścianie: chwilę cofnij
        stuck = speed < 0.03 ? stuck + 1 : 0;
        if (stuck > 40) { reverse = 15; stuck = 0; }
        if (reverse > 0) { reverse--; fwd = false; back = true; }

        press(mc, fwd, back, steer < -4, steer > 4);
    }

    static void save() {
        List<String> lines = new ArrayList<>();
        for (Point p : path) lines.add(p.x + ";" + p.z + ";" + p.speed);
        try { Files.write(FILE, lines); } catch (Exception e) { status = "Błąd zapisu"; }
    }

    static void load() {
        try {
            if (!Files.exists(FILE)) return;
            for (String line : Files.readAllLines(FILE)) {
                String[] s = line.split(";");
                path.add(new Point(Double.parseDouble(s[0]), Double.parseDouble(s[1]), Double.parseDouble(s[2])));
            }
        } catch (Exception e) { path.clear(); }
    }

    static class Menu extends Screen {
        final String[] items = {"Nagrywaj  [F8]", "Zakończ nagrywanie  [F9]", "Odtwarzaj  [F6]", "Stop  [F7]",
                "Wyprzedzenie  -", "Wyprzedzenie  +", "Usuń trasę"};

        Menu() { super(Text.literal("Łódka")); }

        @Override public boolean shouldPause() { return false; }

        int left() { return width / 2 - 110; }
        int top() { return height / 2 - 105; }

        @Override
        public void render(DrawContext c, int mx, int my, float delta) {
            super.render(c, mx, my, delta);
            int x = left(), y = top();
            c.fill(x, y, x + 220, y + 210, 0xE00B2414);
            c.drawBorder(x, y, 220, 210, 0xFF2ECC71);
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
                    case 6 -> { stopPlaying(client, "Zatrzymano"); recording = false; path.clear(); save(); status = "Usunięto"; }
                }
                return true;
            }
            return super.mouseClicked(mx, my, button);
        }
    }
}
