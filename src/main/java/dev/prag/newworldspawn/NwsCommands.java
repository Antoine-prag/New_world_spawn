package dev.prag.newworldspawn;

import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.prag.newworldspawn.log.NwsLog;
import net.minecraft.commands.CommandSourceStack;

import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterCommandsEvent;


/**
 * Commandes :
 * - /spawn : teleporte dans la dimension d'accueil (delai 5 s, annule si interaction).
 * - /setspawn all|here|off : (OP) tous les joueurs qui se connectent arrivent dans la dimension spawn ;
 *   all|here enregistrent AUSSI la position exacte de l'op comme point d'arrivee des TP.
 *   Ne change JAMAIS le respawn/lit : uniquement le point d'arrivee a la connexion.
 * - /randomtp [joueur] : (OP uniquement) sortie de la dimension spawn vers un point aleatoire de
 *   l'overworld (chunk genere ASYNCHRONE, thread worker : aucun lag serveur).
 */
@EventBusSubscriber(modid = NewWorldSpawn.MODID)
public final class NwsCommands
{
    private NwsCommands()
    {
    }

    private static final net.minecraft.util.RandomSource RANDOM = net.minecraft.util.RandomSource.create();

    @SubscribeEvent
    public static void onRegisterCommands(final RegisterCommandsEvent event)
    {
        final var dispatcher = event.getDispatcher();
        dispatcher.register(Commands.literal("spawn").executes(NwsCommands::spawnCmd));
        dispatcher.register(Commands.literal("setspawn")
            .requires(src -> src.hasPermission(2))
            .then(Commands.argument("mode", StringArgumentType.word())
                .suggests((throwContext, builder) ->
                    builder.suggest("all").suggest("here").suggest("off").buildFuture())
                .executes(NwsCommands::setSpawnCmd)));
        dispatcher.register(Commands.literal("randomtp")
            .requires(src -> src.hasPermission(2)) // OP uniquement (joueur et <joueur>)
            .executes(NwsCommands::randomTpSelf)
            .then(Commands.argument("joueur", EntityArgument.player())
                .requires(src -> src.hasPermission(2))
                .executes(NwsCommands::randomTpPlayer)));
        dispatcher.register(Commands.literal("spawnexport")
            .requires(src -> src.hasPermission(2))
            .executes(NwsCommands::spawnExport));
        dispatcher.register(Commands.literal("spawnimport")
            .requires(src -> src.hasPermission(2))
            .executes(ctx -> NwsCommands.spawnImport(ctx, "spawn.zip"))
            .then(Commands.argument("fichier", StringArgumentType.word())
                .suggests((throwContext, builder) -> {
                    NwsCommands.listExportNames(throwContext.getSource().getServer())
                        .forEach(builder::suggest);
                    return builder.buildFuture();
                })
                .executes(ctx -> NwsCommands.spawnImport(ctx,
                    StringArgumentType.getString(ctx, "fichier")))));
        NwsLog.info("Commandes enregistrees : /spawn, /setspawn all|here|off, /randomtp [joueur], "
            + "/spawnexport, /spawnimport [fichier]");
    }

    // ------------------------------------------------------------------ /spawn

    /**
     * Destination du hub = le spot EXACT enregistre par /setspawn all|here (l'endroit ou
     * l'op a tape la commande, ex : dans un bateau), sinon fallback ancien (0.5, spawnY, 0.5).
     */
    private static SpawnState spotState(final MinecraftServer server)
    {
        return SpawnState.get(server);
    }

    static int spawnCmd(final CommandContext<CommandSourceStack> ctx)
    {
        if (!(ctx.getSource().getEntity() instanceof final ServerPlayer p))
        {
            ctx.getSource().sendFailure(Component.literal("Commande joueur uniquement."));
            return 0;
        }
        final ServerLevel level = GameEvents.spawnLevel(p.getServer());
        if (level == null)
        {
            p.sendSystemMessage(Component.literal("§cDimension d'accueil indisponible (voir logs/newworldspawn.log)."));
            return 0;
        }
        if (GameEvents.inSpawnDim(p))
        {
            p.sendSystemMessage(Component.literal("§7Vous êtes déjà dans la dimension d'accueil."));
            return 0;
        }
        final SpawnState st = spotState(p.getServer());
        final double x = st.destX(level);
        final double y = st.destY(level);
        final double z = st.destZ(level);
        final float yaw = st.destYaw(p.getYRot());
        final float pitch = st.destPitch(p.getXRot());
        final int delaySec = SpawnConfig.SPAWN_DELAY_SECONDS.get();
        if (delaySec <= 0)
        {
            p.teleportTo(level, x, y, z, yaw, pitch);
            p.fallDistance = 0.0f;
            p.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
            TeleportGuard.guard(p, level, x, y, z, y - 0.5);
            p.sendSystemMessage(Component.literal("§aBienvenue dans la dimension d'accueil !"));
        }
        else
        {
            SpawnTeleports.schedule(p, level, x, y, z, yaw, pitch, delaySec * 20);
            p.sendSystemMessage(Component.literal("§7Téléportation au spawn dans §e" + delaySec
                + "s§7 — n'interagissez pas, ne bougez pas et ne subissez pas de dégâts, sinon elle est annulée."));
        }
        return Command.SINGLE_SUCCESS;
    }

    // ------------------------------------------------------------------ /setspawn all|here|off

    static int setSpawnCmd(final CommandContext<CommandSourceStack> ctx)
    {
        final String mode = StringArgumentType.getString(ctx, "mode").toLowerCase();
        final MinecraftServer server = ctx.getSource().getServer();
        final ServerPlayer self = ctx.getSource().getEntity() instanceof final ServerPlayer p ? p : null;
        switch (mode)
        {
            case "all" ->
            {
                // /setspawn all = flag + le spot devient l'endroit EXACT ou se trouve l'op
                // (on refait /setspawn all apres avoir (re)place le point d'accueil).
                if (self == null || !GameEvents.inSpawnDim(self))
                {
                    // pas dans la dimension : on bascule juste le flag, le spot reste l'ancien
                    SpawnState.set(server, true);
                    NwsLog.info("/setspawn all (hors dimension, spot inchangé) : tous les joueurs qui se connectent arrivent dans la dimension spawn.");
                    ctx.getSource().sendSuccess(() -> Component.literal(
                        "§aOK : tous les joueurs qui se connectent arrivent dans la dimension d'accueil.§7 "
                            + "Position d'arrivée inchangée — mettez-vous à l'endroit voulu (dans la dimension) et tapez §e/setspawn here§7 pour la (re)définir."), false);
                }
                else
                {
                    SpawnState.setSpot(server, true, self.getX(), self.getY(), self.getZ(), self.getYRot(), self.getXRot());
                    NwsLog.info("/setspawn all : flag + spot = position exacte de l'op ({} {} {})", self.getX(), self.getY(), self.getZ());
                    ctx.getSource().sendSuccess(() -> Component.literal(
                        "§aOK : tous les joueurs qui se connectent arrivent dans la dimension d'accueil, §fà l'endroit exact où vous êtes§a."
                            + " §7(les lits gardent le respawn en priorité après /c home)."), false);
                }
            }
            case "here" ->
            {
                if (self == null || !GameEvents.inSpawnDim(self))
                {
                    ctx.getSource().sendFailure(Component.literal(
                        "§cCommande joueur, à exécuter DANS la dimension d'accueil (à l'endroit voulu)."));
                    return 0;
                }
                final boolean cur = SpawnState.get(server).forceSpawnAll;
                SpawnState.setSpot(server, cur, self.getX(), self.getY(), self.getZ(), self.getYRot(), self.getXRot());
                NwsLog.info("/setspawn here : spot = position exacte de l'op ({} {} {}, yaw {})", self.getX(), self.getY(), self.getZ(), self.getYRot());
                ctx.getSource().sendSuccess(() -> Component.literal(
                    "§aOK : point d'arrivée du spawn = votre position exacte (x" + String.format("%.2f", self.getX())
                        + " y" + String.format("%.2f", self.getY()) + " z" + String.format("%.2f", self.getZ()) + ")."), false);
            }
            case "off" ->
            {
                SpawnState.set(server, false); // ecrit IMMEDIATEMENT sur disque
                NwsLog.info("/setspawn off : retour au spawn vanilla a la connexion.");
                ctx.getSource().sendSuccess(() -> Component.literal(
                    "§aOK : spawn à la connexion = vanilla."), true);
            }
            default -> ctx.getSource().sendFailure(Component.literal("§cUsage : /setspawn <all|here|off>"));
        }
        return Command.SINGLE_SUCCESS;
    }

    // ------------------------------------------------------------------ /spawnexport, /spawnimport

    /**
     * /spawnexport : exporte la dimension spawn complete (region, entites, poi, data)
     * + l'etat (/setspawn all, spot) vers newworldspawn/exports/spawn.zip.
     */
    static int spawnExport(final CommandContext<CommandSourceStack> ctx)
    {
        try
        {
            final java.nio.file.Path zipPath = SpawnIO.export(ctx.getSource().getServer());
            final long size = java.nio.file.Files.size(zipPath);
            ctx.getSource().sendSuccess(() -> Component.literal(
                "§aDimension spawn exportée : §f" + zipPath.getFileName() + "§a ("
                    + (size / 1024) + " Ko) dans §fnewworldspawn/exports/§a."), false);
            return Command.SINGLE_SUCCESS;
        }
        catch (final Exception e)
        {
            NwsLog.info("Echec de l'export spawn : {}", e.toString());
            ctx.getSource().sendFailure(Component.literal("§cEchec de l'export : " + e.getMessage()));
            return 0;
        }
    }

    /**
     * /spawnimport [fichier] : restaure la dimension spawn depuis une archive exportée
     * (fichiers + etat /setspawn) et recharge la dimension immédiatement.
     */
    static int spawnImport(final CommandContext<CommandSourceStack> ctx, final String file)
    {
        final MinecraftServer server = ctx.getSource().getServer();
        final java.nio.file.Path zipPath = SpawnIO.resolveZip(server, file);
        if (!java.nio.file.Files.isRegularFile(zipPath))
        {
            ctx.getSource().sendFailure(Component.literal(
                "§cArchive introuvable : " + zipPath.getFileName()
                    + " (placez le zip dans newworldspawn/exports/)"));
            return 0;
        }
        try
        {
            SpawnIO.importZip(server, zipPath);
            ctx.getSource().sendSuccess(() -> Component.literal(
                "§aDimension spawn importée depuis §f" + zipPath.getFileName()
                    + "§a, déjà rechargée (bordure + pré-generation refaites)."), false);
            return Command.SINGLE_SUCCESS;
        }
        catch (final Exception e)
        {
            NwsLog.info("Echec de l'import spawn depuis {} : {}", zipPath, e.toString());
            ctx.getSource().sendFailure(Component.literal("§cEchec de l'import : " + e.getMessage()));
            return 0;
        }
    }

    private static java.util.List<String> listExportNames(final MinecraftServer server)
    {
        return SpawnIO.listExports(server).stream()
            .map(name -> name.endsWith(".zip") ? name.substring(0, name.length() - 4) : name)
            .toList();
    }

    // ------------------------------------------------------------------ /randomtp [joueur]

    static int randomTpSelf(final CommandContext<CommandSourceStack> ctx)
    {
        if (!(ctx.getSource().getEntity() instanceof final ServerPlayer p))
        {
            ctx.getSource().sendFailure(Component.literal("Commande joueur uniquement."));
            return 0;
        }
        randomTp(p, null);
        return Command.SINGLE_SUCCESS;
    }

    static int randomTpPlayer(final CommandContext<CommandSourceStack> ctx)
    {
        try
        {
            final ServerPlayer target = EntityArgument.getPlayer(ctx, "joueur");
            // le message de confirmation est envoye a la TP REELLE (generation async),
            // pas a la reception de la commande
            randomTp(target, () -> ctx.getSource().sendSuccess(() -> Component.literal(
                "§a" + target.getName().getString() + " téléporté aléatoirement."), true));
        }
        catch (final com.mojang.brigadier.exceptions.CommandSyntaxException e)
        {
            ctx.getSource().sendFailure(Component.literal("§cJoueur introuvable."));
        }
        return Command.SINGLE_SUCCESS;
    }

    /**
     * Surface GARANTIE SANS LAG : le chunk est genere ASYNCHRONE sur un thread worker
     * (ServerChunkCache#getChunkFuture depuis un thread hors main) — le thread principal
     * ne genere plus JAMAIS de chunk pour /randomtp. Avant : jusqu'a 25 chunks FULL
     * generes EN SYNCHRONE dans le tick de la commande = gros lags serveur.
     *
     * FIX v1.0.15 : le ticket UNKNOWN pose par getChunkFuture expire en 1 tick — sur un
     * serveur modde la generation prend plus longtemps, le future echouait et AUCUNE TP
     * n'avait lieu. On pose donc AVANT chaque essai un ticket FORCED (aucun timeout) sur
     * le thread principal, retire apres l'essai ; la generation va ainsi toujours au bout.
     */
    private static final int RANDOMTP_MAX_ATTEMPTS = 10;

    private static void randomTp(final ServerPlayer p, final Runnable onSuccess)
    {
        final ServerLevel over = p.getServer().overworld();
        final int range = SpawnConfig.RANDOM_TP_RANGE.get();
        randomTpAttempt(p, over, range, 0, null, onSuccess);
    }

    /**
     * Un essai = 1 chunk genere asynchrone. S'appelle a nouveau (essaie suivant) depuis
     * le callback du future, toujours ramene sur le thread principal via server.execute.
     */
    private static void randomTpAttempt(final ServerPlayer p, final ServerLevel over, final int range,
        final int attempt, final int[] lastCandidate, final Runnable onSuccess)
    {
        if (attempt >= RANDOMTP_MAX_ATTEMPTS)
        {
            // pas de terre trouvee (grand ocean) : dernier point candidat (surface de l'eau)
            if (lastCandidate != null)
            {
                finishRandomTp(p, over, lastCandidate[0], lastCandidate[1], lastCandidate[2], false, onSuccess);
            }
            else if (!p.isRemoved())
            {
                p.sendSystemMessage(Component.literal("§c/randomtp : aucun point trouvé, réessayez."));
            }
            return;
        }
        final int x = Mth.randomBetweenInclusive(RANDOM, -range, range);
        final int z = Mth.randomBetweenInclusive(RANDOM, -range, range);
        final int cx = x >> 4;
        final int cz = z >> 4;
        final net.minecraft.world.level.ChunkPos pos = new net.minecraft.world.level.ChunkPos(cx, cz);
        // Ticket FORCED (aucun timeout) pose sur le thread principal : garantit que la
        // generation asynchrone se termine meme si le ticket UNKNOWN de getChunkFuture
        // expire. Retire dans TOUS les cas dans le callback (sauf TP reussie juste avant).
        over.getChunkSource().addRegionTicket(net.minecraft.server.level.TicketType.FORCED, pos, 0, pos);
        // getChunkFuture bloque le thread principal s'il est appele DEPUIS celui-ci
        // (managedBlock) : on saute d'abord sur un thread worker, la generation se fait
        // alors 100 % hors main.
        java.util.concurrent.CompletableFuture
            .supplyAsync(() -> over.getChunkSource().getChunkFuture(cx, cz,
                net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true),
                net.minecraft.Util.backgroundExecutor())
            .thenCompose(f -> f)
            .whenComplete((result, error) -> over.getServer().execute(() -> {
                final net.minecraft.world.level.chunk.ChunkAccess chunk =
                    (error == null && result != null && result.isSuccess()) ? result.orElse(null) : null;
                if (p.isRemoved())
                {
                    over.getChunkSource().removeRegionTicket(
                        net.minecraft.server.level.TicketType.FORCED, pos, 0, pos);
                    return;
                }
                if (chunk == null)
                {
                    over.getChunkSource().removeRegionTicket(
                        net.minecraft.server.level.TicketType.FORCED, pos, 0, pos);
                    NwsLog.info("/randomtp : generation async du chunk ({},{}) impossible ({}), nouvel essai",
                        cx, cz, error != null ? error.toString()
                            : result != null && result.getError() != null ? result.getError() : "erreur chunk");
                    randomTpAttempt(p, over, range, attempt + 1, lastCandidate, onSuccess);
                    return;
                }
                final int y = chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
                final int min = over.getSeaLevel() + 1;      // ocean : jamais sous la surface de l'eau
                final int max = over.getMaxBuildHeight() - 2; // jamais au-dessus du plafond
                final int cy = Math.min(Math.max(y, min), max);
                if (cy > over.getSeaLevel() + 2)
                {
                    finishRandomTp(p, over, x, cy, z, true, onSuccess); // terre ferme
                    over.getChunkSource().removeRegionTicket(
                        net.minecraft.server.level.TicketType.FORCED, pos, 0, pos);
                }
                else
                {
                    over.getChunkSource().removeRegionTicket(
                        net.minecraft.server.level.TicketType.FORCED, pos, 0, pos);
                    randomTpAttempt(p, over, range, attempt + 1, new int[] { x, cy, z }, onSuccess);
                }
            }));
    }

    /**
     * TP finale : le chunk destination vient d'etre genere asynchrone, le getChunk
     * de securite est donc un cache-hit (aucune generation synchrone).
     */
    private static void finishRandomTp(final ServerPlayer p, final ServerLevel over,
        final int x, final int y, final int z, final boolean land, final Runnable onSuccess)
    {
        over.getChunk(x >> 4, z >> 4, net.minecraft.world.level.chunk.status.ChunkStatus.FULL, true);
        final String from = p.level().dimension().location().toString();
        p.teleportTo(over, x + 0.5, y, z + 0.5, p.getYRot(), p.getXRot());
        p.fallDistance = 0.0f;
        p.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
        TeleportGuard.guard(p, over, x + 0.5, y, z + 0.5, y - 0.5);
        final String ou = land ? "terre ferme" : "surface de l'eau";
        p.sendSystemMessage(Component.literal("§aTéléporté vers §fx " + x + ", z " + z
            + " §7(" + ou + ")."));
        if (onSuccess != null)
        {
            onSuccess.run();
        }
        NwsLog.info("/randomtp : {} (depuis {}) -> x{} z{} y{} ({})", p.getName().getString(), from,
            x, z, y, ou);
    }
}
