package net.aulcolonies;

import net.aulcolonies.config.AulConfig;
import net.aulcolonies.core.ModBootstrap;
import net.aulcolonies.core.ServerSession;
import net.aulcolonies.persistence.VillageSavedData;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.storage.DimensionDataStorage;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Настоящий рестарт сессии мода через изолированный файл сохранений ({@code aul_colonies_villages.dat} в своём каталоге
 * теста, как в {@code BuilderGameTest}): сессия работает поверх журналов файла, при «рестарте» прежний бутстрап
 * останавливается, файл записывается и закрывается, а новый бутстрап открывает его заново и видит только то, что попало
 * в файл. Мир (жители с тегами, блоки, метки) остаётся тем же — так и при настоящем рестарте сервера.
 */
final class SessionFile {
    private final GameTestHelper helper;
    private final AulConfig config;
    private final Path file;
    private DimensionDataStorage storage;
    private VillageSavedData.Loaded loaded;
    private int restarts;

    private SessionFile(GameTestHelper helper, AulConfig config, Path directory) {
        this.helper = helper;
        this.config = config;
        this.file = directory.resolve(VillageSavedData.ID + ".dat");
        open();
        helper.assertTrue(loaded.available(), "Fresh isolated file must be writable: " + loaded.diagnostic());
    }

    /** Новый каталог {@code <gameDir>/<name>/case-*}: у каждого сценария свой файл. */
    static SessionFile create(GameTestHelper helper, AulConfig config, String name) {
        try {
            var base = net.fabricmc.loader.api.FabricLoader.getInstance().getGameDir().resolve(name);
            Files.createDirectories(base);
            return new SessionFile(helper, config, Files.createTempDirectory(base, "case-"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void open() {
        storage = new DimensionDataStorage(file.getParent(), null, helper.getLevel().getServer().registryAccess());
        loaded = VillageSavedData.open(storage, file);
    }

    /** Запущенный бутстрап, сессия которого читает и пишет журналы этого файла. */
    ModBootstrap start() {
        var current = loaded;
        var bootstrap = new ModBootstrap(config, "1.0", "1.21.11", ignored -> new ServerSession(config, current.villages(), current.available(),
                current.diagnostic(), current.warehouses(), current.reservations(), current.constructions(), current.priorities()));
        bootstrap.start(helper.getLevel().getServer());
        return bootstrap;
    }

    /**
     * Рестарт: прежний бутстрап больше не тикает и останавливается, журналы записываются в файл и закрываются; новый бутстрап
     * открывает файл заново. Подсистемы с собственным экземпляром (переселение, основание) тест создаёт заново сам.
     */
    ModBootstrap restart(ModBootstrap previous) {
        previous.stop(helper.getLevel().getServer());
        close();
        open();
        helper.assertTrue(loaded.available() && loaded.diagnostic().equals("ready"), "The saved file must reopen: " + loaded.diagnostic());
        restarts++;
        return start();
    }

    VillageSavedData.Loaded loaded() { return loaded; }

    int restarts() { return restarts; }

    /** Записывает и закрывает журналы в конце сценария. */
    void close() {
        storage.saveAndJoin();
        storage.close();
    }
}
