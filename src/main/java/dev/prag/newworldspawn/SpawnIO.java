package dev.prag.newworldspawn;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.prag.newworldspawn.mixin.MinecraftServerAccessor;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.progress.ChunkProgressListener;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.border.BorderChangeListener;
import net.minecraft.world.level.dimension.LevelStem;
import net.minecraft.world.level.storage.DerivedLevelData;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.WorldData;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.LevelEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Export / import de la dimension d'accueil sous forme d'archive .zip (meme principe
 * que l'export/import des mondes donjon) : la dimension complete (region, entites, poi,
 * data -> toute la construction du spawn) plus un fichier de metadonnees avec l'etat
 * du mod (/setspawn all + spot exact).
 *
 * - /spawnexport        : <save>/newworldspawn/exports/spawn.zip
 * - /spawnimport <zip>  : restaure les fichiers + l'etat, recharge la dimension A CHAUD
 *   (les joueurs presents sont renvoyes au spawn vanilla de l'overworld pendant l'operation).
 */
public final class SpawnIO
{
    private static final Logger LOGGER = LoggerFactory.getLogger("NewWorldSpawn");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final String META_ENTRY = "newworldspawn-spawn.json";
    public static final String DIMENSION_PREFIX = "dimension/";
    public static final int FORMAT = 1;

    /** Metadonnees embarquees dans l'archive (entree racine {@link #META_ENTRY}). */
    public static final class Metadata
    {
        public int format = FORMAT;
        public long exportedAt;
        public String modVersion;
        public StateData state;
    }

    /** Copie de l'etat persistant (SpawnState) embarquee dans l'archive. */
    public static final class StateData
    {
        public boolean forceSpawnAll;
        public boolean spotSet;
        public double spotX = 0.5, spotY = 64.0, spotZ = 0.5;
        public float spotYaw = 0.0f, spotPitch = 0.0f;
    }

    // ------------------------------------------------------------------ export

    public static Path exportsDir(final MinecraftServer server)
    {
        return server.getWorldPath(LevelResource.ROOT).resolve("newworldspawn").resolve("exports");
    }

    /**
     * Exporte la dimension spawn vers <code>newworldspawn/exports/spawn.zip</code>.
     * Les chunks et entites sont d'abord flushes sur disque. Retourne le chemin de l'archive.
     */
    public static Path export(final MinecraftServer server) throws IOException
    {
        final ServerLevel level = GameEvents.spawnLevel(server);
        if (level != null)
        {
            // flush complet : level data + chunks + entites
            level.save(null, true, false);
        }
        final Path dimensionPath = dimensionPath(server);
        if (!Files.isDirectory(dimensionPath))
        {
            throw new IOException("Aucune donnee sur le disque pour la dimension spawn (" + dimensionPath + ")");
        }
        final Path exports = exportsDir(server);
        Files.createDirectories(exports);
        final Path zipPath = exports.resolve("spawn.zip");

        final Metadata metadata = new Metadata();
        metadata.exportedAt = System.currentTimeMillis();
        metadata.modVersion = net.neoforged.fml.ModList.get()
            .getModContainerById(NewWorldSpawn.MODID)
            .map(c -> c.getModInfo().getVersion().toString())
            .orElse("?");
        final SpawnState st = SpawnState.get(server);
        metadata.state = new StateData();
        metadata.state.forceSpawnAll = st.forceSpawnAll;
        metadata.state.spotSet = st.spotSet;
        metadata.state.spotX = st.spotX;
        metadata.state.spotY = st.spotY;
        metadata.state.spotZ = st.spotZ;
        metadata.state.spotYaw = st.spotYaw;
        metadata.state.spotPitch = st.spotPitch;

        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(zipPath), StandardCharsets.UTF_8))
        {
            putJson(zip, META_ENTRY, metadata);
            try (Stream<Path> stream = Files.walk(dimensionPath))
            {
                for (final Path file : stream.filter(Files::isRegularFile).toList())
                {
                    final String entryName = DIMENSION_PREFIX + dimensionPath.relativize(file)
                        .toString().replace('\\', '/');
                    zip.putNextEntry(new ZipEntry(entryName));
                    Files.copy(file, zip);
                    zip.closeEntry();
                }
            }
        }
        LOGGER.info("Dimension spawn exportee vers {} ({} octets)", zipPath, Files.size(zipPath));
        return zipPath;
    }

    // ------------------------------------------------------------------ import

    /** Resout un nom de fichier (avec ou sans extension) vers un zip du dossier exports. */
    public static Path resolveZip(final MinecraftServer server, final String file)
    {
        String clean = file.trim();
        if (!clean.toLowerCase().endsWith(".zip"))
        {
            clean = clean + ".zip";
        }
        // getFileName : l'argument ne peut pas sortir du dossier exports
        final String fileName = Paths.get(clean).getFileName().toString();
        return exportsDir(server).resolve(fileName);
    }

    public static List<String> listExports(final MinecraftServer server)
    {
        final Path dir = exportsDir(server);
        if (!Files.isDirectory(dir))
        {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir))
        {
            return stream.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".zip"))
                .map(p -> p.getFileName().toString())
                .sorted()
                .toList();
        }
        catch (final IOException e)
        {
            LOGGER.warn("Impossible de lister {}", dir, e);
            return List.of();
        }
    }

    /**
     * Importe une archive exportee (par {@link #export}) : restaure les fichiers de la
     * dimension + l'etat (/setspawn all, spot), puis recharge la dimension A CHAUD.
     *
     * @return le chemin de l'archive importee
     */
    public static Path importZip(final MinecraftServer server, final Path zipPath) throws IOException
    {
        if (!Files.isRegularFile(zipPath))
        {
            throw new IOException("Archive introuvable : " + zipPath);
        }
        final Metadata metadata = readMetadata(zipPath);
        if (metadata.state == null)
        {
            throw new IOException("Metadonnees invalides dans " + zipPath.getFileName());
        }

        // 1. les joueurs presents dans la dimension sortent AVANT le dechargement
        final ServerLevel level = GameEvents.spawnLevel(server);
        if (level != null)
        {
            final ServerLevel over = server.overworld();
            for (final ServerPlayer p : List.copyOf(level.players()))
            {
                SpawnTeleports.cancelServer(p);
                TeleportGuard.cancel(p.getUUID());
                final var pos = over.getSharedSpawnPos();
                p.teleportTo(over, pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5,
                    over.getSharedSpawnAngle(), 0.0f);
                p.sendSystemMessage(net.minecraft.network.chat.Component.literal(
                    "§7La dimension d'accueil est rechargée (import) — vous avez été renvoyé au spawn de l'overworld."));
            }
            level.save(null, true, false);
            unloadLevel(server, level);
        }

        // 2. les fichiers de la dimension sont remplaces par ceux de l'archive
        extractDimension(zipPath, dimensionPath(server));

        // 3. l'etat (/setspawn all + spot) est restaure depuis les metadonnees
        final SpawnState st = new SpawnState();
        st.forceSpawnAll = metadata.state.forceSpawnAll;
        st.spotSet = metadata.state.spotSet;
        st.spotX = metadata.state.spotX;
        st.spotY = metadata.state.spotY;
        st.spotZ = metadata.state.spotZ;
        st.spotYaw = metadata.state.spotYaw;
        st.spotPitch = metadata.state.spotPitch;
        SpawnState.restore(server, st);

        // 4. la dimension est rechargee immediatement (bordure + pre-generation comprises)
        createLevelNow(server);
        LOGGER.info("Dimension spawn importee depuis {} (modVersion {})",
            zipPath.getFileName(), metadata.modVersion);
        return zipPath;
    }

    // ------------------------------------------------------------------ rechargement a chaud

    private static Path dimensionPath(final MinecraftServer server)
    {
        return ((MinecraftServerAccessor) server).nws$getStorageSource()
            .getDimensionPath(GameEvents.SPAWN_DIM);
    }

    /** Decharge proprement la dimension spawn (comme stopServer le fait pour chaque niveau). */
    private static void unloadLevel(final MinecraftServer server, final ServerLevel level)
    {
        ((MinecraftServerAccessor) server).nws$getLevels().remove(GameEvents.SPAWN_DIM);
        server.markWorldsDirty();
        NeoForge.EVENT_BUS.post(new LevelEvent.Unload(level));
        try
        {
            level.close();
        }
        catch (final IOException e)
        {
            LOGGER.warn("Erreur en fermant la dimension spawn (dechargement import)", e);
        }
    }

    /** Recree la ServerLevel de la dimension spawn (LevelStem du datapack deja present). */
    private static void createLevelNow(final MinecraftServer server)
    {
        final ResourceKey<Level> key = GameEvents.SPAWN_DIM;
        final LevelStem stem = server.registryAccess().registryOrThrow(Registries.LEVEL_STEM)
            .get(key.location());
        if (stem == null)
        {
            throw new IllegalStateException("LevelStem newworldspawn:spawn introuvable (datapack manquant ?)");
        }
        final ServerLevel overworld = server.overworld();
        final WorldData worldData = server.getWorldData();
        final DerivedLevelData levelData = new DerivedLevelData(worldData, worldData.overworldData());
        final long obfuscatedSeed = BiomeManager.obfuscateSeed(worldData.worldGenOptions().seed());
        final MinecraftServerAccessor accessor = (MinecraftServerAccessor) server;
        final ServerLevel level = new ServerLevel(
            server,
            net.minecraft.Util.backgroundExecutor(),
            accessor.nws$getStorageSource(),
            levelData,
            key,
            stem,
            NoOpChunkProgressListener.INSTANCE,
            worldData.isDebugWorld(),
            obfuscatedSeed,
            List.of(),
            false,
            overworld.getRandomSequences());
        accessor.nws$getLevels().put(key, level);
        server.markWorldsDirty();
        overworld.getWorldBorder().addListener(
            new BorderChangeListener.DelegateBorderChangeListener(level.getWorldBorder()));
        server.getPlayerList().addWorldborderListener(level);
        NeoForge.EVENT_BUS.post(new LevelEvent.Load(level));

        GameEvents.resetSpawnYCache();
        GameEvents.applyBorderAndPreload(server);
    }

    // ------------------------------------------------------------------ lecture zip

    private static Metadata readMetadata(final Path zipPath) throws IOException
    {
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(zipPath), StandardCharsets.UTF_8))
        {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null)
            {
                if (META_ENTRY.equals(entry.getName()))
                {
                    try (Reader reader = new InputStreamReader(zip, StandardCharsets.UTF_8))
                    {
                        final Metadata metadata = GSON.fromJson(reader, Metadata.class);
                        if (metadata == null || metadata.format != FORMAT)
                        {
                            throw new IOException("Format d'archive non supporte (format="
                                + (metadata == null ? "?" : metadata.format) + ", attendu " + FORMAT + ")");
                        }
                        return metadata;
                    }
                }
            }
        }
        throw new IOException("Archive sans " + META_ENTRY + " (ce n'est pas un export New World Spawn)");
    }

    private static void extractDimension(final Path zipPath, final Path dimensionPath) throws IOException
    {
        final Path normalizedTarget = dimensionPath.toAbsolutePath().normalize();
        deleteRecursively(normalizedTarget);
        Files.createDirectories(normalizedTarget);
        try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(zipPath), StandardCharsets.UTF_8))
        {
            ZipEntry entry;
            final byte[] buffer = new byte[8192];
            while ((entry = zip.getNextEntry()) != null)
            {
                final String entryName = entry.getName();
                if (!entryName.startsWith(DIMENSION_PREFIX) || entry.isDirectory())
                {
                    continue;
                }
                final Path target = normalizedTarget
                    .resolve(entryName.substring(DIMENSION_PREFIX.length()))
                    .normalize();
                if (!target.startsWith(normalizedTarget))
                {
                    throw new IOException("Entree suspecte dans l'archive : " + entryName);
                }
                Files.createDirectories(target.getParent());
                try (OutputStream out = Files.newOutputStream(target))
                {
                    int read;
                    while ((read = zip.read(buffer)) != -1)
                    {
                        out.write(buffer, 0, read);
                    }
                }
            }
        }
    }

    private static void deleteRecursively(final Path path) throws IOException
    {
        if (!Files.exists(path))
        {
            return;
        }
        try (Stream<Path> stream = Files.walk(path))
        {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try
                {
                    Files.deleteIfExists(p);
                }
                catch (final IOException e)
                {
                    throw new RuntimeException(e);
                }
            });
        }
    }

    private static void putJson(final ZipOutputStream zip, final String entryName, final Metadata metadata)
        throws IOException
    {
        zip.putNextEntry(new ZipEntry(entryName));
        // pas de try-with-resources : fermer le writer fermerait le zip entier
        final Writer writer = new java.io.OutputStreamWriter(zip, StandardCharsets.UTF_8);
        GSON.toJson(metadata, writer);
        writer.flush();
        zip.closeEntry();
    }

    private enum NoOpChunkProgressListener implements ChunkProgressListener
    {
        INSTANCE;

        @Override
        public void updateSpawnPos(final ChunkPos pos)
        {
        }

        @Override
        public void onStatusChange(final ChunkPos pos, final net.minecraft.world.level.chunk.status.ChunkStatus status)
        {
        }

        @Override
        public void start()
        {
        }

        @Override
        public void stop()
        {
        }
    }

    private SpawnIO()
    {
    }
}
