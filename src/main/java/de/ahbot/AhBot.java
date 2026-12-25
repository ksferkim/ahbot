package de.ahbot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AhBot implements ClientModInitializer {
    // ===== Einstellungen =====
    private static final double MAX_PREIS = 1_000_000;   // kauft nur DARUNTER
    private static final long PAUSE_MS = 1000;           // Pause zwischen zwei Suchen
    private static final long TIMEOUT_MS = 3000;         // max. Warten auf ein Menü
    private static final String BEFEHL = "ah end crystal";

    private static final Pattern PREIS = Pattern.compile(
            "(?:(?:price|preis)\\s*:?\\s*\\$?|\\$)\\s*(\\d[\\d.,]*)\\s*([kmb])?(?![a-z])");

    private enum Status { SUCHEN, WARTE_AUF_AH, WARTE_AUF_BESTAETIGUNG }

    private KeyBinding taste;
    private boolean aktiv, tasteWarUnten;
    private Status status = Status.SUCHEN;
    private long seit, naechsteSuche;
    private int alteSyncId = -1;

    @Override
    public void onInitializeClient() {
        taste = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "AH Bot an/aus", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_T,
                KeyBinding.Category.create(Identifier.of("ahbot", "main"))));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    }

    private void tick(MinecraftClient mc) {
        if (mc.player == null || mc.interactionManager == null) {
            aktiv = false;
            return;
        }
        // Taste direkt abfragen, damit man den Bot auch bei offenem Menü stoppen kann
        int code = KeyBindingHelper.getBoundKeyOf(taste).getCode();
        boolean unten = code > 0 && InputUtil.isKeyPressed(mc.getWindow(), code);
        boolean erlaubt = mc.currentScreen == null || mc.currentScreen instanceof GenericContainerScreen;
        if (unten && !tasteWarUnten && erlaubt) {
            aktiv = !aktiv;
            status = Status.SUCHEN;
            naechsteSuche = 0;
            if (!aktiv && mc.currentScreen != null) mc.player.closeHandledScreen();
            melde(mc, aktiv ? "Bot gestartet" : "Bot gestoppt");
        }
        tasteWarUnten = unten;
        while (taste.wasPressed()) { }
        if (!aktiv) return;

        long jetzt = System.currentTimeMillis();
        if (status == Status.SUCHEN) {
            if (jetzt < naechsteSuche) return;
            if (mc.currentScreen != null) {
                if (mc.currentScreen instanceof GenericContainerScreen) mc.player.closeHandledScreen();
                return;
            }
            mc.player.networkHandler.sendChatCommand(BEFEHL);
            status = Status.WARTE_AUF_AH;
            seit = jetzt;
            return;
        }

        if (jetzt - seit > TIMEOUT_MS) {
            neuSuchen(mc);
            return;
        }
        if (!(mc.currentScreen instanceof GenericContainerScreen screen)) return;
        GenericContainerScreenHandler menu = screen.getScreenHandler();
        int anzahl = menu.getRows() * 9;

        if (status == Status.WARTE_AUF_AH) {
            boolean geladen = false;
            for (int i = 0; i < anzahl; i++) {
                ItemStack stack = menu.getSlot(i).getStack();
                if (stack.isEmpty()) continue;
                geladen = true;
                if (!istEchterCrystal(stack)) continue;
                double preis = preisVon(stack);
                if (preis <= 0 || preis >= MAX_PREIS) continue;

                alteSyncId = menu.syncId;
                klick(mc, menu, i);
                melde(mc, "Versuche Kauf für " + (long) preis);
                status = Status.WARTE_AUF_BESTAETIGUNG;
                seit = jetzt;
                return;
            }
            // Menü ist da, aber nichts Passendes
            if (geladen && jetzt - seit > 250) neuSuchen(mc);
            return;
        }

        // Bestätigungsmenü
        String titel = screen.getTitle().getString().toLowerCase(Locale.ROOT);
        if (menu.syncId == alteSyncId && !titel.contains("confirm") && !titel.contains("bestät")) return;

        boolean crystalDa = false;
        int gruen = -1;
        for (int i = 0; i < anzahl; i++) {
            ItemStack stack = menu.getSlot(i).getStack();
            if (istEchterCrystal(stack)) {
                double preis = preisVon(stack);
                if (preis >= MAX_PREIS) {          // Preis hat sich geändert
                    neuSuchen(mc);
                    return;
                }
                crystalDa = true;
            }
            if (stack.isOf(Items.LIME_STAINED_GLASS_PANE) || stack.isOf(Items.GREEN_STAINED_GLASS_PANE)
                    || stack.isOf(Items.LIME_CONCRETE) || stack.isOf(Items.LIME_WOOL)) {
                if (gruen < 0) gruen = i;
            }
        }
        // Nur bestätigen, wenn wirklich ein End Crystal im Menü liegt
        if (crystalDa && gruen >= 0) {
            klick(mc, menu, gruen);
            melde(mc, "Kauf bestätigt");
            status = Status.SUCHEN;
            naechsteSuche = jetzt + PAUSE_MS;
        }
    }

    private static boolean istEchterCrystal(ItemStack stack) {
        // richtiges Item und nicht umbenannt
        return stack.isOf(Items.END_CRYSTAL) && stack.get(DataComponentTypes.CUSTOM_NAME) == null;
    }

    private static double preisVon(ItemStack stack) {
        LoreComponent lore = stack.get(DataComponentTypes.LORE);
        if (lore == null) return -1;
        for (Text zeile : lore.lines()) {
            Matcher m = PREIS.matcher(zeile.getString().toLowerCase(Locale.ROOT));
            if (!m.find()) continue;
            String zahl = m.group(1);
            String suffix = m.group(2);
            if (suffix != null) {
                zahl = zahl.replace(',', '.');
            } else {
                zahl = zahl.replaceAll("[.,](?=\\d{3}(\\D|$))", "").replace(',', '.');
            }
            try {
                double wert = Double.parseDouble(zahl);
                if (suffix == null) return wert;
                return wert * switch (suffix) { case "k" -> 1e3; case "m" -> 1e6; default -> 1e9; };
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return -1;
    }

    private static void klick(MinecraftClient mc, GenericContainerScreenHandler menu, int slot) {
        mc.interactionManager.clickSlot(menu.syncId, slot, 0, SlotActionType.PICKUP, mc.player);
    }

    private void neuSuchen(MinecraftClient mc) {
        if (mc.currentScreen instanceof GenericContainerScreen) mc.player.closeHandledScreen();
        status = Status.SUCHEN;
        naechsteSuche = System.currentTimeMillis() + PAUSE_MS;
    }

    private static void melde(MinecraftClient mc, String text) {
        mc.player.sendMessage(Text.literal("[AH Bot] " + text), false);
    }
}
