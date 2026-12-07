package net.aulcolonies.citizen;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** Единое определение ролей, их переводы и серверная чистота байткода мода. */
class ProfessionDefinitionTest {
    @Test
    void everyRoleHasRussianAndEnglishNameAndColor() throws IOException {
        var en = lang("en_us");
        var ru = lang("ru_ru");
        var colors = new HashSet<Integer>();
        for (var profession : Profession.values()) {
            var key = profession.translationKey();
            assertTrue(key.matches("profession\\.aul_colonies\\.[a-z_]+"), key);
            assertTrue(en.has(key) && !en.get(key).getAsString().isBlank(), "en_us lacks " + key);
            assertTrue(ru.has(key) && !ru.get(key).getAsString().isBlank(), "ru_ru lacks " + key);
            // Fallback сервера и английский перевод совпадают, русский действительно переведён.
            assertEquals(profession.englishName(), en.get(key).getAsString(), key);
            assertTrue(ru.get(key).getAsString().codePoints().anyMatch(c -> Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC),
                    "ru_ru must be Russian for " + key);
            assertTrue(profession.color() > 0 && profession.color() <= 0xFFFFFF, "Color of " + profession);
            assertTrue(colors.add(profession.color()), "Duplicate color of " + profession);
            assertEquals(profession, Profession.byId(profession.id()).orElseThrow(), "ID must round-trip");
        }
        assertEquals(keys(en), keys(ru), "Both languages must define the same profession keys");
        assertEquals(Profession.values().length, keys(en).size(), "No translations for removed roles");
    }

    @Test
    void storedIdIsNotATranslatedName() {
        for (var profession : Profession.values()) {
            assertTrue(profession.id().matches("[a-z_]+"), profession.id());
        }
        assertTrue(Profession.byId("Лесоруб").isEmpty());
        assertTrue(Profession.byId("Lumberjack").isEmpty());
        assertTrue(Profession.byId("LUMBERJACK").isEmpty());
    }

    /**
     * У мода нет клиентского entrypoint. Client-only ссылки допустимы только в пакете mixin.client,
     * который подключён исключительно секцией client конфига mixin и не используется остальным кодом.
     */
    @Test
    void modBytecodeHasNoClientOnlyReferences() throws IOException, URISyntaxException {
        var root = Path.of(Profession.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertTrue(Files.isDirectory(root.resolve("net/aulcolonies")), "Expected compiled main classes in " + root);
        var forbidden = List.of("net/minecraft/client/", "com/mojang/blaze3d/", "net/fabricmc/fabric/api/client/",
                "net/fabricmc/api/ClientModInitializer");
        var offenders = new ArrayList<String>();
        int classes = 0;
        try (Stream<Path> files = Files.walk(root)) {
            for (var file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                classes++;
                var name = root.relativize(file).toString().replace('\\', '/');
                if (name.startsWith(CLIENT_MIXINS)) continue;
                var bytes = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
                for (var reference : forbidden) {
                    if (bytes.contains(reference)) offenders.add(name + " -> " + reference);
                }
                if (bytes.contains(CLIENT_MIXINS)) offenders.add(name + " -> " + CLIENT_MIXINS);
            }
        }
        assertTrue(classes > 10, "Too few classes scanned: " + classes);
        assertEquals(List.of(), offenders);
        JsonObject mixins;
        try (var stream = ProfessionDefinitionTest.class.getResourceAsStream("/aul_colonies.mixins.json")) {
            assertNotNull(stream, "mixin config");
            mixins = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
        }
        for (var common : mixins.getAsJsonArray("mixins")) assertFalse(common.getAsString().startsWith("client."), common.getAsString());
        for (var client : mixins.getAsJsonArray("client")) {
            var mixin = client.getAsString();
            assertTrue(mixin.startsWith("client."), mixin);
            assertTrue(Files.isRegularFile(root.resolve(CLIENT_MIXINS + mixin.substring("client.".length()) + ".class")), mixin);
        }
    }

    private static final String CLIENT_MIXINS = "net/aulcolonies/mixin/client/";

    private static JsonObject lang(String code) throws IOException {
        var resource = "/assets/aul_colonies/lang/" + code + ".json";
        try (var stream = ProfessionDefinitionTest.class.getResourceAsStream(resource)) {
            assertNotNull(stream, resource);
            return JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static Set<String> keys(JsonObject lang) {
        var keys = new HashSet<String>();
        for (var key : lang.keySet()) if (key.startsWith("profession.aul_colonies.")) keys.add(key);
        return keys;
    }
}
