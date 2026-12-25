package pl.narzedzia;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.*;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerCommandSendEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;
import java.time.Duration;
import org.bukkit.block.Block;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import java.io.File;
import java.io.IOException;
import java.util.*;

public final class Narzedzia extends JavaPlugin implements Listener {

    private static final Set<String> MOJE = Set.of("home", "sethome", "delhome", "repair", "repairall", "fly");

    private static final class Domy implements InventoryHolder {
        final Map<Integer, String> sloty = new HashMap<>(); // slot -> nazwa domu
        Inventory inv;
        @Override public Inventory getInventory() { return inv; }
    }

    private final Map<UUID, BukkitTask> teleporty = new HashMap<>();
    private static final int MAX_HOMOW = 11;
    private static final int MAX_OFERT = 27; // tyle przyjmuje BosyRynek

    private final Set<UUID> latajacy = new HashSet<>(); // komu włączyliśmy latanie
    private final Map<UUID, Location[]> rogi = new HashMap<>();
    private File plik;
    private YamlConfiguration dane;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        plik = new File(getDataFolder(), "data.yml");
        dane = new YamlConfiguration();
        if (plik.exists()) {
            // uszkodzonego pliku (itemy z rynku!) nie nadpisujemy pustym
            try { dane.load(plik); }
            catch (Exception e) { throw new IllegalStateException("Nie można wczytać data.yml", e); }
        }
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::pilnujLatania, 10L, 10L);
    }

    @Override
    public void onDisable() {
        Bukkit.getOnlinePlayers().forEach(this::wylaczFly);
        for (Player p : Bukkit.getOnlinePlayers())
            if (p.getOpenInventory().getTopInventory().getHolder() instanceof Domy) p.closeInventory();
    }

    private void zapisz() {
        try { dane.save(plik); }
        catch (IOException e) { getLogger().severe("Nie można zapisać data.yml: " + e.getMessage()); }
    }

    private static void msg(CommandSender s, String tekst, NamedTextColor kolor) { s.sendMessage(Component.text(tekst, kolor)); }

    // ---------- rangi i limity ----------

    /** Ranga z pluginu Rangi; bez niego każdy jest graczem. */
    private String ranga(Player p) {
        Plugin rangi = Bukkit.getPluginManager().getPlugin("Rangi");
        if (rangi == null) return "gracz";
        String r = YamlConfiguration.loadConfiguration(new File(rangi.getDataFolder(), "data.yml"))
                .getString(p.getUniqueId().toString(), "gracz");
        return switch (r) { // nazwy sprzed tłumaczenia
            case "owner" -> "wlasciciel";
            case "coowner" -> "wspolwlasciciel";
            case "headadmin" -> "glownyadmin";
            case "jradmin" -> "mlodszyadmin";
            case "jrmod" -> "mlodszymod";
            case "chatmod" -> "czatmod";
            case "helper" -> "pomocnik";
            default -> r;
        };
    }

    private String limit(Player p, String co) {
        String wartosc = getConfig().getString("limity." + ranga(p) + "." + co);
        return wartosc != null ? wartosc : getConfig().getString("limity.gracz." + co, "nie");
    }

    private int liczba(Player p, String co) {
        try { return Math.min(co.equals("homy") ? MAX_HOMOW : MAX_OFERT, Integer.parseInt(limit(p, co))); }
        catch (NumberFormatException e) { return 0; }
    }

    private static long czas(String v) {
        if (v.equals("0")) return 0;
        if (!v.matches("\\d{1,5}[smhd]")) return -1;
        long n = Long.parseLong(v.substring(0, v.length() - 1));
        return switch (v.charAt(v.length() - 1)) {
            case 's' -> n;
            case 'm' -> n * 60;
            case 'h' -> n * 3600;
            default -> n * 86400;
        };
    }

    // ---------- blokada komend ----------

    /** EssentialsX ma te same komendy, więc kierujemy je tutaj. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void przekieruj(PlayerCommandPreprocessEvent e) {
        String m = e.getMessage();
        String pierwsze = m.split(" ", 2)[0];
        String nazwa = pierwsze.substring(1).toLowerCase(Locale.ROOT);
        if (MOJE.contains(nazwa)) e.setMessage("/narzedzia:" + nazwa + m.substring(pierwsze.length()));
    }

    private Set<String> dozwolone(Player p) {
        Set<String> out = new HashSet<>(getConfig().getStringList("komendy-wszyscy"));
        out.addAll(getConfig().getStringList("komendy-rang." + ranga(p)));
        out.addAll(MOJE); // własne komendy same sprawdzają rangę
        out.addAll(List.of("rynek", "wystaw", "shop")); // BosyRynek
        return out;
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void blokuj(PlayerCommandPreprocessEvent e) {
        Player p = e.getPlayer();
        if (p.isOp()) return;
        String nazwa = e.getMessage().substring(1).split(" ", 2)[0].toLowerCase(Locale.ROOT);
        // z dwukropkiem przepuszczamy tylko własne przekierowania (np. /minecraft:ban jest zablokowane)
        if (nazwa.startsWith("narzedzia:")) nazwa = nazwa.substring("narzedzia:".length());
        else if (nazwa.equals("kity:kit")) nazwa = "kit";
        if (!dozwolone(p).contains(nazwa)) {
            e.setCancelled(true);
            msg(p, "Nie masz dostępu do tej komendy.", NamedTextColor.RED);
        }
    }

    /** Limit ofert na rynku zależny od rangi: liczymy oferty zapisane przez BosyRynek. */
    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void onWystaw(PlayerCommandPreprocessEvent e) {
        String nazwa = e.getMessage().substring(1).split(" ", 2)[0].toLowerCase(Locale.ROOT);
        if (!nazwa.equals("wystaw") && !nazwa.equals("bosyrynek:wystaw")) return;
        Plugin rynek = Bukkit.getPluginManager().getPlugin("BosyRynek");
        if (rynek == null) return;
        Player p = e.getPlayer();
        ConfigurationSection oferty = YamlConfiguration.loadConfiguration(new File(rynek.getDataFolder(), "rynek.yml"))
                .getConfigurationSection("oferty");
        long moje = oferty == null ? 0 : oferty.getKeys(false).stream()
                .filter(id -> p.getUniqueId().toString().equals(oferty.getString(id + ".seller"))).count();
        int max = liczba(p, "rynek");
        if (moje >= max) {
            e.setCancelled(true);
            msg(p, "Twoja ranga może mieć " + max + " ofert na rynku (masz " + moje + ").", NamedTextColor.RED);
        }
    }

    /** Zablokowane komendy nie pojawiają się w podpowiedziach. */
    @EventHandler
    public void onPodpowiedzi(PlayerCommandSendEvent e) {
        if (e.getPlayer().isOp()) return;
        Set<String> ok = dozwolone(e.getPlayer());
        e.getCommands().removeIf(c -> !ok.contains(c));
    }

    // ---------- komendy ----------

    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] a) {
        if (cmd.getName().equals("ustawrange")) { ustaw(s, a); return true; }
        if (cmd.getName().equals("dozwol") || cmd.getName().equals("zablokuj")) { dostep(s, cmd.getName().equals("dozwol"), a); return true; }
        if (cmd.getName().equals("strefaspawn")) { strefa(s, a); return true; }
        if (!(s instanceof Player p)) { msg(s, "Tylko w grze.", NamedTextColor.RED); return true; }
        switch (cmd.getName()) {
            case "home" -> { if (a.length == 0) menu(p); else dom(p, "home", a); }
            case "sethome", "delhome" -> dom(p, cmd.getName(), a);
            case "fly" -> fly(p);
            case "repair" -> napraw(p, "repair", false);
            case "repairall" -> napraw(p, "repairall", true);
            default -> { }
        }
        return true;
    }

    /** /dozwol i /zablokuj: bez rangi zmienia listę dla wszystkich, z rangą listę tej rangi. */
    private void dostep(CommandSender s, boolean dodaj, String[] a) {
        if (a.length < 1 || a.length > 2) {
            msg(s, "Użycie: /" + (dodaj ? "dozwol" : "zablokuj") + " <komenda> <ranga|all>", NamedTextColor.RED);
            return;
        }
        String komenda = a[0].toLowerCase(Locale.ROOT).replaceFirst("^/", "");
        if (!komenda.matches("[\\p{L}\\p{N}_-]{1,32}") || (a.length == 2 && !a[1].matches("[a-z]{2,20}"))) {
            msg(s, "Zła nazwa komendy lub rangi.", NamedTextColor.RED);
            return;
        }
        boolean wszyscy = a.length == 1 || a[1].equalsIgnoreCase("all");
        String sciezka = wszyscy ? "komendy-wszyscy" : "komendy-rang." + a[1];
        // "zablokuj ... all" zabiera komendę także z list poszczególnych rang
        ConfigurationSection rangi = getConfig().getConfigurationSection("komendy-rang");
        if (!dodaj && wszyscy && rangi != null)
            for (String r : rangi.getKeys(false)) {
                List<String> l = new ArrayList<>(rangi.getStringList(r));
                if (l.remove(komenda)) rangi.set(r, l);
            }
        List<String> lista = new ArrayList<>(getConfig().getStringList(sciezka));
        lista.remove(komenda);
        if (dodaj) lista.add(komenda);
        getConfig().set(sciezka, lista);
        saveConfig();
        Bukkit.getOnlinePlayers().forEach(Player::updateCommands); // odświeża podpowiedzi
        msg(s, (dodaj ? "Dozwolono /" : "Zablokowano /") + komenda + (wszyscy ? " dla wszystkich" : " dla rangi " + a[1]),
                NamedTextColor.GREEN);
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command cmd, String alias, String[] a) {
        boolean dostep = cmd.getName().equals("dozwol") || cmd.getName().equals("zablokuj");
        if (!dostep || a.length != 2) return null;
        return java.util.stream.Stream.of("all", "gracz", "vip", "svip", "mvip", "kvip", "vsvip", "lgvip", "media", "mediaplus",
                        "tworca", "ziom", "mikolaj", "pomocnik", "czatmod", "mlodszymod", "mod", "technik", "mlodszyadmin",
                        "admin", "glownyadmin", "wspolwlasciciel", "wlasciciel")
                .filter(r -> r.startsWith(a[1].toLowerCase(Locale.ROOT))).toList();
    }

    private void ustaw(CommandSender s, String[] a) {
        boolean ok = a.length == 3 && a[0].matches("[a-z]{2,20}");
        String co = ok ? a[1].toLowerCase(Locale.ROOT) : "";
        String v = ok ? a[2].toLowerCase(Locale.ROOT) : "";
        if (co.equals("fly") && (v.equals("tak") || v.equals("nie"))) {
            getConfig().set("limity." + a[0] + ".fly", v);
            saveConfig();
            msg(s, a[0] + ": fly = " + v, NamedTextColor.GREEN);
            return;
        }
        boolean liczbowe = co.equals("homy") || co.equals("rynek");
        boolean naprawa = co.equals("repair") || co.equals("repairall");
        if (!(liczbowe && v.matches("\\d{1,2}") && Integer.parseInt(v) <= (co.equals("homy") ? MAX_HOMOW : MAX_OFERT)) && !(naprawa && (v.equals("nie") || czas(v) >= 0))) {
            msg(s, "/ustawrange <ranga> homy <0-11> | rynek <0-27> | fly <tak|nie>", NamedTextColor.RED);
            msg(s, "/ustawrange <ranga> repair|repairall <nie|0|30s|10m|1h|1d>", NamedTextColor.RED);
            return;
        }
        getConfig().set("limity." + a[0] + "." + co, liczbowe ? (Object) Integer.parseInt(v) : v);
        saveConfig();
        msg(s, a[0] + ": " + co + " = " + v, NamedTextColor.GREEN);
    }

    // ---------- fly ----------

    private boolean wStrefie(Location l) {
        int x = l.getBlockX(), z = l.getBlockZ();
        return l.getWorld().getName().equals(dane.getString("strefa.swiat"))
                && x >= dane.getInt("strefa.x1") && x <= dane.getInt("strefa.x2")
                && z >= dane.getInt("strefa.z1") && z <= dane.getInt("strefa.z2");
    }

    private boolean mozeLatac(Player p) { return p.isOp() || limit(p, "fly").equals("tak"); }

    private void fly(Player p) {
        if (latajacy.contains(p.getUniqueId())) {
            wylaczFly(p);
            msg(p, "Latanie wyłączone.", NamedTextColor.YELLOW);
            return;
        }
        if (!mozeLatac(p)) { msg(p, "Twoja ranga nie może latać.", NamedTextColor.RED); return; }
        if (!wStrefie(p.getLocation())) { msg(p, "Latać można tylko na spawnie.", NamedTextColor.RED); return; }
        if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) return;
        latajacy.add(p.getUniqueId());
        p.setAllowFlight(true);
        msg(p, "Latanie włączone (tylko na spawnie).", NamedTextColor.GREEN);
    }

    private void wylaczFly(Player p) {
        if (!latajacy.remove(p.getUniqueId())) return;
        if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) return;
        if (p.isFlying()) // żeby nie zginąć od upadku
            p.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, 20 * 15, 0, false, false));
        p.setFlying(false);
        p.setAllowFlight(false);
    }

    private void pilnujLatania() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!latajacy.contains(p.getUniqueId())) continue;
            if (!wStrefie(p.getLocation()) || !mozeLatac(p)) {
                wylaczFly(p);
                msg(p, "Opuściłeś spawn - latanie wyłączone.", NamedTextColor.YELLOW);
            } else if (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE) {
                p.setAllowFlight(true);
            }
        }
    }

    private void strefa(CommandSender s, String[] a) {
        String co = a.length == 1 ? a[0] : "";
        if (co.equals("usun")) {
            dane.set("strefa", null);
            zapisz();
            msg(s, "Usunięto strefę spawn.", NamedTextColor.GREEN);
            return;
        }
        if (!(s instanceof Player p) || (!co.equals("1") && !co.equals("2"))) {
            msg(s, "Użycie: /strefaspawn 1, /strefaspawn 2 albo /strefaspawn usun", NamedTextColor.RED);
            return;
        }
        Block b = p.getTargetBlockExact(50);
        Location[] l = rogi.computeIfAbsent(p.getUniqueId(), k -> new Location[2]);
        l[co.equals("1") ? 0 : 1] = b != null ? b.getLocation() : p.getLocation();
        msg(p, "Zaznaczono róg " + co, NamedTextColor.GREEN);
        if (l[0] == null || l[1] == null || !l[0].getWorld().equals(l[1].getWorld())) return;
        dane.set("strefa.swiat", l[0].getWorld().getName());
        dane.set("strefa.x1", Math.min(l[0].getBlockX(), l[1].getBlockX()));
        dane.set("strefa.x2", Math.max(l[0].getBlockX(), l[1].getBlockX()));
        dane.set("strefa.z1", Math.min(l[0].getBlockZ(), l[1].getBlockZ()));
        dane.set("strefa.z2", Math.max(l[0].getBlockZ(), l[1].getBlockZ()));
        zapisz();
        rogi.remove(p.getUniqueId());
        msg(p, "Zapisano strefę spawn.", NamedTextColor.GREEN);
    }

    // ---------- home ----------

    private void dom(Player p, String cmd, String[] a) {
        String nazwa = a.length > 0 ? a[0].toLowerCase(Locale.ROOT) : "dom";
        if (!nazwa.matches("[\\p{L}\\p{N}_]{1,16}")) { msg(p, "Zła nazwa (litery i cyfry, do 16).", NamedTextColor.RED); return; }
        String baza = "homy." + p.getUniqueId();
        ConfigurationSection s = dane.getConfigurationSection(baza);
        Set<String> domy = s == null ? Set.of() : s.getKeys(false);
        if (cmd.equals("sethome")) {
            int max = liczba(p, "homy");
            if (!domy.contains(nazwa) && domy.size() >= max) { msg(p, "Twoja ranga może mieć " + max + " domów.", NamedTextColor.RED); return; }
            dane.set(baza + "." + nazwa, p.getLocation());
            zapisz();
            msg(p, "Ustawiono dom " + nazwa, NamedTextColor.GREEN);
            return;
        }
        if (!domy.contains(nazwa)) {
            msg(p, domy.isEmpty() ? "Nie masz domu. Wpisz /sethome" : "Twoje domy: " + String.join(", ", domy), NamedTextColor.YELLOW);
            return;
        }
        if (cmd.equals("delhome")) {
            dane.set(baza + "." + nazwa, null);
            zapisz();
            msg(p, "Usunięto dom " + nazwa, NamedTextColor.GREEN);
            return;
        }
        teleport(p, nazwa);
    }

    /** Odliczanie jak na serwerach PvP: ruch albo obrażenia przerywają. */
    private void teleport(Player p, String nazwa) {
        Location cel = dane.getLocation("homy." + p.getUniqueId() + "." + nazwa);
        if (cel == null) { msg(p, "Nie ma takiego domu.", NamedTextColor.RED); return; }
        anuluj(p);
        int czekanie = p.isOp() ? 0 : getConfig().getInt("home-czekanie", 5);
        Location start = p.getLocation();
        teleporty.put(p.getUniqueId(), new BukkitRunnable() {
            int zostalo = czekanie;
            @Override public void run() {
                if (!p.isOnline() || p.isDead()) { anuluj(p); return; }
                if (!p.getWorld().equals(start.getWorld()) || p.getLocation().distanceSquared(start) > 1) {
                    p.showTitle(tytul("Teleportacja przerwana", "Nie ruszaj się!", NamedTextColor.RED));
                    anuluj(p);
                    return;
                }
                if (zostalo <= 0) {
                    anuluj(p);
                    p.teleport(cel);
                    p.playSound(cel, Sound.ENTITY_ENDERMAN_TELEPORT, 0.8f, 1.2f);
                    p.showTitle(tytul("Dom " + nazwa, "Przeteleportowano", NamedTextColor.GREEN));
                    return;
                }
                p.showTitle(tytul("Teleportacja za " + zostalo + "s", "Nie ruszaj się", NamedTextColor.GOLD));
                p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 0.8f, 1.2f);
                zostalo--;
            }
        }.runTaskTimer(this, 0L, 20L));
    }

    private void anuluj(Player p) {
        BukkitTask t = teleporty.remove(p.getUniqueId());
        if (t != null) t.cancel();
    }

    private static Title tytul(String gora, String dol, NamedTextColor kolor) {
        return Title.title(Component.text(gora, kolor), Component.text(dol, NamedTextColor.GRAY),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(1200), Duration.ofMillis(200)));
    }

    @EventHandler(ignoreCancelled = true)
    public void onObrazenia(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && teleporty.containsKey(p.getUniqueId())) {
            anuluj(p);
            p.showTitle(tytul("Teleportacja przerwana", "Otrzymałeś obrażenia", NamedTextColor.RED));
        }
    }

    @EventHandler public void onQuit(PlayerQuitEvent e) {
        anuluj(e.getPlayer());
        wylaczFly(e.getPlayer());
    }

    // ---------- menu domów ----------

    private static Component linia(String s, NamedTextColor kolor) {
        return Component.text(s, kolor).decoration(TextDecoration.ITALIC, false);
    }

    private static ItemStack lozko(Material typ, String nazwa, NamedTextColor kolor, Component... opis) {
        ItemStack item = new ItemStack(typ);
        ItemMeta m = item.getItemMeta();
        m.displayName(linia(nazwa, kolor));
        m.lore(List.of(opis));
        item.setItemMeta(m);
        return item;
    }

    private static String odstep(int piksele) {
        StringBuilder out = new StringBuilder();
        int zostalo = -piksele;
        for (int bit = 7; bit >= 0; bit--)
            while (zostalo >= 1 << bit) { out.append((char) (0xF800 + bit)); zostalo -= 1 << bit; }
        return out.toString();
    }

    private void menu(Player p) {
        Domy menu = new Domy();
        Key font = Key.key("skrzynki", "gui");
        String tytul = "Twoje domy";
        menu.inv = Bukkit.createInventory(menu, 54, Component.text() // ta sama ramka co w skrzynkach
                .append(Component.text(odstep(-8) + (char) 0xE002, NamedTextColor.WHITE).font(font))
                .append(Component.text(odstep(88 - tytul.length() * 3 - 177)).font(font))
                .append(Component.text(tytul, NamedTextColor.WHITE))
                .build());
        ConfigurationSection s = dane.getConfigurationSection("homy." + p.getUniqueId());
        List<String> domy = s == null ? new ArrayList<>() : new ArrayList<>(s.getKeys(false));
        int max = liczba(p, "homy");
        // najpierw ustawione, potem wolne (numerowane), na końcu zablokowane
        List<String> pola = new ArrayList<>(domy);
        for (int n = 1; pola.size() < max && n <= 60; n++)
            if (!domy.contains(String.valueOf(n))) pola.add(String.valueOf(n));
        int razem = MAX_HOMOW;
        for (int i = 0; i < razem; i++) {
            int slot = (1 + i / 7) * 9 + 1 + i % 7;
            String nazwa = i < pola.size() ? pola.get(i) : null;
            if (nazwa == null) {
                menu.inv.setItem(slot, lozko(Material.RED_BED, "Zablokowane", NamedTextColor.RED,
                        linia("Wyższa ranga daje więcej domów", NamedTextColor.GRAY)));
                continue;
            }
            menu.sloty.put(slot, nazwa);
            Location l = domy.contains(nazwa) ? dane.getLocation("homy." + p.getUniqueId() + "." + nazwa) : null;
            menu.inv.setItem(slot, domy.contains(nazwa)
                    ? lozko(Material.LIME_BED, "Dom " + nazwa, NamedTextColor.GREEN,
                        linia(l == null ? "Świat niedostępny"
                                : l.getWorld().getName() + "  " + l.getBlockX() + " " + l.getBlockY() + " " + l.getBlockZ(), NamedTextColor.GRAY),
                        linia("LPM - teleportuj", NamedTextColor.YELLOW),
                        linia("Shift + PPM - usuń", NamedTextColor.RED))
                    : lozko(Material.LIGHT_GRAY_BED, "Wolne miejsce " + nazwa, NamedTextColor.GRAY,
                        linia("Kliknij, aby ustawić dom tutaj", NamedTextColor.YELLOW)));
        }
        p.openInventory(menu.inv);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Domy menu)) return;
        e.setCancelled(true);
        String nazwa = menu.sloty.get(e.getRawSlot());
        if (nazwa == null || !(e.getWhoClicked() instanceof Player p)) return;
        boolean ustawiony = dane.contains("homy." + p.getUniqueId() + "." + nazwa);
        boolean usun = e.isShiftClick() && e.isRightClick();
        boolean lewy = e.isLeftClick();
        Bukkit.getScheduler().runTask(this, () -> {
            if (!ustawiony) { dom(p, "sethome", new String[]{nazwa}); menu(p); }
            else if (usun) { dom(p, "delhome", new String[]{nazwa}); menu(p); }
            else if (lewy) { p.closeInventory(); teleport(p, nazwa); }
        });
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Domy) e.setCancelled(true);
    }

    // ---------- repair ----------

    private void napraw(Player p, String co, boolean wszystko) {
        String limit = limit(p, co);
        long przerwa = czas(limit);
        if (przerwa < 0) { msg(p, "Twoja ranga nie może używać /" + co, NamedTextColor.RED); return; }
        String klucz = co + "." + p.getUniqueId();
        long zostalo = (dane.getLong(klucz) + przerwa * 1000 - System.currentTimeMillis() + 999) / 1000;
        if (przerwa > 0 && zostalo > 0) {
            msg(p, "Możesz użyć za " + zostalo / 3600 + "h " + zostalo % 3600 / 60 + "min " + zostalo % 60 + "s", NamedTextColor.YELLOW);
            return;
        }
        int ile = 0;
        if (wszystko) {
            ItemStack[] all = p.getInventory().getContents();
            for (int i = 0; i < all.length; i++)
                if (naprawItem(all[i])) { p.getInventory().setItem(i, all[i]); ile++; }
        } else {
            ItemStack reka = p.getInventory().getItemInMainHand();
            if (naprawItem(reka)) { p.getInventory().setItemInMainHand(reka); ile = 1; }
        }
        if (ile == 0) { msg(p, "Nie ma czego naprawiać.", NamedTextColor.YELLOW); return; }
        dane.set(klucz, System.currentTimeMillis());
        zapisz();
        msg(p, "Naprawiono itemy: " + ile, NamedTextColor.GREEN);
        p.playSound(p.getLocation(), Sound.BLOCK_ANVIL_USE, 0.6f, 1.2f);
    }

    private static boolean naprawItem(ItemStack item) {
        if (item == null || item.getType().isAir()) return false;
        if (!(item.getItemMeta() instanceof Damageable d) || !d.hasDamage()) return false;
        d.setDamage(0);
        item.setItemMeta(d);
        return true;
    }
}
