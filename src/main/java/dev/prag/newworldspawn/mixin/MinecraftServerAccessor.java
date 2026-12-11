package dev.prag.newworldspawn.mixin;

import java.util.Map;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Acces au storageSource et a la map des levels (prives) : necessaires pour
 * exporter/importer la dimension spawn (chemin disque) et la recharger a chaud.
 */
@Mixin(MinecraftServer.class)
public interface MinecraftServerAccessor
{
    @Accessor("storageSource")
    LevelStorageSource.LevelStorageAccess nws$getStorageSource();

    @Accessor("levels")
    Map<ResourceKey<Level>, ServerLevel> nws$getLevels();
}
