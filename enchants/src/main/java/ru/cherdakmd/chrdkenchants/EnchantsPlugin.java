package ru.cherdakmd.chrdkenchants;

import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import ru.cherdakmd.chrdkregister.ConfigUpgrader;
import ru.cherdakmd.chrdkregister.Messages;
import ru.cherdakmd.chrdkregister.configuration.ConfigSnapshot;
import ru.cherdakmd.chrdkregister.api.ChrdkEnchantsApi;
import ru.cherdakmd.chrdkregister.api.ChrdkRegisterApi;

import java.util.List;

/**
 * CHRDK_Enchants — 75 кастомных чар: 60 светлых и 15 проклятий. Источники:
 * зачаровательный стол и жители-библиотекари; книги чар накладываются на
 * наковальне. Книги и чары хранятся в PDC предметов, в инвентарях. Отрицательные метки
 * установленной руды сохраняются в PDC чанков.
 *
 * <p>Эффекты сгруппированы слушателями: ближний бой, стрелы, броня/триггеры
 * здоровья, кирки, светлые чары и проклятия (1.4.128) и периодический сервис аур
 * (скорость/зрение/лава/регенерация/проклятая кровь).</p>
 *
 * <p>С 1.4.128 модуль публикует {@link ChrdkEnchantsApi} в {@code ServicesManager}:
 * другие аддоны накладывают чары, не завися от внутренних классов.</p>
 */
public final class EnchantsPlugin extends JavaPlugin {

    private volatile ChrdkRegisterApi coreApi;
    private volatile ConfigSnapshot<EnchantsConfig> settings;
    private long sourceGeneration;
    long sourceGeneration() { return sourceGeneration; }
    private EnchantItems items;
    private EnchantService service;
    private EnchantGui gui;
    private EnchantHub hub;
    EnchantHub hub() { return hub; }
    private TableListener table;
    private AnvilApplyListener anvil;
    private EnchantWorkshop workshop;
    private BookWorkshopGui bookWorkshop;
    BookWorkshopGui bookWorkshop() { return bookWorkshop; }
    private ScribeGui scribe;
    ScribeGui scribe() { return scribe; }
    EnchantWorkshop workshop() { return workshop; }
    AnvilApplyListener anvil() { return anvil; }
    private EnchantLibraryListener library;
    EnchantLibraryListener library() { return library; }
    private EnchantCommandHandler commandHandler;
    private AuraService auras;
    private PveEffectsListener pve;
    private UtilityEffectsListener utility;
    private ToolEffectsListener tools;
    private MiningUtilityListener miningUtility;
    private BowEffectsListener bowEffects;
    private EnchantsApiBridge apiBridge;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        ru.cherdakmd.chrdkregister.api.VisualConfigMigration.apply(this);
        ConfigUpgrader.apply(this);
        if (!tryReloadEnchantsConfig()) {
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        try {
            if (coreApi == null || ChrdkRegisterApi.class.getField("API_VERSION").getInt(null) < 41)
                throw new IllegalStateException("Нужен Core API 41+");
        } catch (ReflectiveOperationException | RuntimeException failure) {
            getLogger().severe("Чары остановлены: нужен CHRDK_Core с API 41+");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        this.items = new EnchantItems(this);
        this.service = new EnchantService(this, items);
        this.gui = new EnchantGui(this);
        this.hub = new EnchantHub(this);
        Bukkit.getPluginManager().registerEvents(hub, this);
        this.commandHandler = new EnchantCommandHandler(this);
        this.auras = new AuraService(this);

        this.table = new TableListener(this);
        Bukkit.getPluginManager().registerEvents(table, this);
        this.library = new EnchantLibraryListener(this);
        Bukkit.getPluginManager().registerEvents(library, this);
        Bukkit.getPluginManager().registerEvents(new NewBookLootVisualListener(this), this);
        Bukkit.getPluginManager().registerEvents(new NewVillagerBookVisualListener(this), this);
        Bukkit.getPluginManager().registerEvents(new NewTableBookVisualListener(this), this);
        for (var player : Bukkit.getOnlinePlayers()) library.queue(player);
        this.pve = new PveEffectsListener(this);
        Bukkit.getPluginManager().registerEvents(pve, this);
        Bukkit.getPluginManager().registerEvents(new AnchorListener(this), this);
        Bukkit.getPluginManager().registerEvents(new HarvestReplantListener(this), this);
        this.utility = new UtilityEffectsListener(this);
        Bukkit.getPluginManager().registerEvents(utility, this);
        Bukkit.getPluginManager().registerEvents(new VillagerListener(this), this);
        workshop = new EnchantWorkshop(this);
        Bukkit.getPluginManager().registerEvents(workshop, this);
        bookWorkshop = new BookWorkshopGui(this);
        Bukkit.getPluginManager().registerEvents(bookWorkshop, this);
        scribe = new ScribeGui(this);
        Bukkit.getPluginManager().registerEvents(scribe, this);
        // 2.0.16: надванильные уровни ванильных чар — ДО AnvilApplyListener (HIGH):
        // наша пара живёт там, этот слушатель трогает только ванильные слияния.
        Bukkit.getPluginManager().registerEvents(new VanillaMergeListener(this), this);
        anvil = new AnvilApplyListener(this);
        Bukkit.getPluginManager().registerEvents(anvil, this);
        Bukkit.getPluginManager().registerEvents(new GrindstoneListener(this), this);
        Bukkit.getPluginManager().registerEvents(new MeleeEffectsListener(this), this);
        var arrowExplosionGuard = new ArrowExplosionGuard();
        Bukkit.getPluginManager().registerEvents(arrowExplosionGuard, this);
        this.bowEffects = new BowEffectsListener(this, arrowExplosionGuard);
        Bukkit.getPluginManager().registerEvents(bowEffects, this);
        var armorEffects = new ArmorEffectsListener(this);
        Bukkit.getPluginManager().registerEvents(armorEffects, this);
        Bukkit.getPluginManager().registerEvents(armorEffects.pvpRetaliation(), this);
        MiningOrigin origin = new MiningOrigin(this);
        Bukkit.getPluginManager().registerEvents(origin, this);
        this.tools = new ToolEffectsListener(this, origin);
        Bukkit.getPluginManager().registerEvents(tools, this);
        this.miningUtility = new MiningUtilityListener(this);
        Bukkit.getPluginManager().registerEvents(miningUtility, this);
        Bukkit.getPluginManager().registerEvents(new PolarityEffectsListener(this), this);
        // 1.4.140: старые предметы с чарами потеряли ванильный урон — чиним на входе.
        Bukkit.getPluginManager().registerEvents(new AttributeRepairListener(this), this);
        Bukkit.getPluginManager().registerEvents(gui, this);
        auras.start();
        this.apiBridge = new EnchantsApiBridge(this);
        Bukkit.getServicesManager().register(ChrdkEnchantsApi.class, apiBridge, this,
                ServicePriority.Normal);

        for (String name : List.of("enchants", "enchantsadmin")) {
            PluginCommand command = getCommand(name);
            if (command != null) {
                command.setExecutor(commandHandler);
                command.setTabCompleter(commandHandler);
            }
        }
        getLogger().info("CHRDK_Enchants включён: " + EnchantRegistry.size() + " чар ("
                + EnchantRegistry.lightCount() + " светлых, "
                + EnchantRegistry.curseCount() + " проклятий).");
    }

    @Override
    public void onDisable() {
        sourceGeneration++;
        ru.cherdakmd.chrdkregister.api.CropReplanting.cancel(this);
        if (table != null) table.clear();
        if (anvil != null) anvil.clear();
        if (workshop != null) workshop.clear();
        if (bookWorkshop != null) bookWorkshop.closeAll();
        if (scribe != null) scribe.closeAll();
        if (library != null) library.clear();
        if (tools != null) tools.clear();
        if (miningUtility != null) miningUtility.clear();
        if (gui != null) gui.stop();
        if (hub != null) hub.closeAll();
        if (pve != null) pve.stop();
        if (utility != null) utility.stop();
        if (auras != null) {
            auras.stop();
        }
        if (bowEffects != null) {
            bowEffects.stopSweep();
        }
        if (apiBridge != null) {
            Bukkit.getServicesManager().unregister(ChrdkEnchantsApi.class, apiBridge);
            apiBridge = null;
        }
        getLogger().info("CHRDK_Enchants выключен.");
    }

    /** Совместимость с прежними внешними вызовами: не публикует непроверенный YAML. */
    public void reloadEnchantsConfig() { tryReloadEnchantsConfig(); }
    @Override public void reloadConfig() {
        if (settings == null) super.reloadConfig();
        else tryReloadEnchantsConfig();
    }
    @Override public org.bukkit.configuration.file.FileConfiguration getConfig() {
        var current = settings;
        return current == null ? super.getConfig() : current.yaml();
    }
    public boolean tryReloadEnchantsConfig() {
        ConfigSnapshot<EnchantsConfig> candidate;
        ChrdkRegisterApi updatedApi;
        try {
            candidate = ConfigSnapshot.load(
                    getDataFolder().toPath().resolve("config.yml"), getResource("config.yml"), EnchantsConfig::parse,
                    (yaml, staged) -> Messages.loadChecked(this, yaml.getString("general.locale", "ru"), staged, settings == null));
            updatedApi = Bukkit.getServicesManager().load(ChrdkRegisterApi.class);
        } catch (java.io.IOException | org.bukkit.configuration.InvalidConfigurationException | RuntimeException | LinkageError failure) {
            if (settings == null) getLogger().severe("Начальные настройки чар не загружены (" + failure.getClass().getSimpleName() + "). Проверьте config.yml/messages.yml.");
            else ConfigSnapshot.rejected(getLogger(), failure);
            return false;
        }
        coreApi = updatedApi;
        settings = candidate; // Единая публикация raw YAML + parsed config + messages.
        sourceGeneration++;
        candidate.committed(getLogger(),
                () -> ru.cherdakmd.chrdkregister.api.CropReplanting.cancel(this),
                () -> { if (table != null) table.clear(); },
                () -> { if (anvil != null) anvil.clear(); },
                () -> { if (workshop != null) workshop.clear(); },
                () -> { if (bookWorkshop != null) bookWorkshop.closeAll(); },
                () -> { if (scribe != null) scribe.closeAll(); },
                () -> { if (library != null) library.clear(); },
                () -> { if (tools != null) tools.clear(); },
                () -> { if (miningUtility != null) miningUtility.clear(); },
                () -> { if (gui != null) gui.closeAll(); },
                () -> { if (hub != null) hub.closeAll(); },
                () -> { if (pve != null) pve.reload(); },
                () -> { if (utility != null) utility.reload(); });
        return true;
    }

    public ChrdkRegisterApi coreApi() {
        return coreApi;
    }

    public Messages messages() {
        return settings.messages();
    }

    public EnchantsConfig config() {
        return settings.value();
    }

    public EnchantItems items() {
        return items;
    }

    public EnchantService service() {
        return service;
    }

    public EnchantGui gui() {
        return gui;
    }

    PveEffectsListener pve() { return pve; }

    public AuraService auras() {
        return auras;
    }
}
