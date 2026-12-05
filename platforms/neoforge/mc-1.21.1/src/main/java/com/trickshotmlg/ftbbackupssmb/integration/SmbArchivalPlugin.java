package com.trickshotmlg.ftbbackupssmb.integration;

import com.trickshotmlg.ftbbackupssmb.config.SmbModConfig;
import com.trickshotmlg.ftbbackupssmb.smb.SmbStorage;
import dev.ftb.mods.ftbbackups.api.IArchivalPlugin;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.fml.loading.FMLPaths;

/** Minecraft 1.21.1 adapter for the shared SMB archival workflow. */
public final class SmbArchivalPlugin implements IArchivalPlugin {
    public static final ResourceLocation ID = ResourceLocation.fromNamespaceAndPath("ftbbackupssmb", "smb");
    private final SmbArchivalWorkflow workflow;

    public SmbArchivalPlugin() {
        this(new SmbArchivalWorkflow(SmbModConfig::snapshot, System::getenv, SmbStorage::new,
                () -> FMLPaths.CONFIGDIR.get().resolve("ftbbackupssmb.toml")));
    }

    public SmbArchivalPlugin(SmbArchivalWorkflow workflow) {
        this.workflow = Objects.requireNonNull(workflow);
    }

    public SmbArchivalPlugin(Supplier<SmbAddonSettings> settings, Function<String, String> environment,
                             SmbArchivalWorkflow.StorageFactory storageFactory) {
        this(new SmbArchivalWorkflow(settings, environment, storageFactory));
    }

    @Override public ResourceLocation getId() { return ID; }
    @Override public String getFileExtension() { return "zip"; }

    @Override
    public long createArchive(ArchivalContext context) throws Exception {
        return workflow.createArchive(context.archivePath(), context.manifest(), context.compressionLevel(),
                context::notifyProcessingFile, message -> context.logger().info("{}", message));
    }

    @Override
    public void restoreArchive(RestorationContext context) throws Exception {
        workflow.restoreArchive(context.archivePath(), context.destinationFolder(), context::notifyProcessingFile,
                message -> context.logger().warn("{}", message));
    }
}
