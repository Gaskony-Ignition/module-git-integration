package com.operametrix.ignition.git.managers;

import com.inductiveautomation.ignition.common.JsonUtilities;
import com.inductiveautomation.ignition.common.gson.JsonElement;
import com.inductiveautomation.ignition.common.gson.JsonObject;
import com.inductiveautomation.ignition.common.tags.TagUtilities;
import com.inductiveautomation.ignition.common.tags.config.CollisionPolicy;
import com.inductiveautomation.ignition.common.tags.config.TagConfigurationModel;
import com.inductiveautomation.ignition.common.tags.model.TagPath;
import com.inductiveautomation.ignition.common.tags.model.TagProvider;
import com.inductiveautomation.ignition.common.tags.paths.BasicTagPath;
import com.inductiveautomation.ignition.common.tags.paths.parser.TagPathParser;
import com.inductiveautomation.ignition.common.util.LoggerEx;
import com.inductiveautomation.ignition.gateway.tags.model.GatewayTagManager;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.operametrix.ignition.git.GatewayHook.getContext;
import static com.operametrix.ignition.git.managers.GitManager.clearDirectory;
import static com.operametrix.ignition.git.managers.GitManager.getProjectFolderPath;
import static com.inductiveautomation.ignition.common.tags.TagUtilities.TAG_GSON;

public class GitTagManager {
    private final static LoggerEx logger = LoggerEx.newBuilder().build(GitTagManager.class);

    public static void importTagManager(String projectName) {
        Path projectDir = getProjectFolderPath(projectName);
        File tagsProjectDir = projectDir.resolve("tags").toFile();

        GatewayTagManager gatewayTagManager = getContext().getTagManager();
        if (tagsProjectDir.exists()) {
            File[] files = tagsProjectDir.listFiles();
            if (files != null) {
                for (File file : files) {
                    String providerName = FilenameUtils.removeExtension(file.getName());
                    TagProvider tagProvider = gatewayTagManager.getTagProvider(providerName);
                    if (tagProvider != null) {
                        try {
                            tagProvider.importTagsAsync(new BasicTagPath(""), FileUtils.readFileToString(file, StandardCharsets.UTF_8.toString()), "JSON", CollisionPolicy.Overwrite, null);
                        } catch (IOException e) {
                            logger.warn("An error occurred while importing '" + providerName + "' tags.", e);
                        }
                    }
                }
            }
        }
    }

    /**
     * The provider's tag configuration under {@code paths}, recursive, local properties only. 8.3's
     * {@code getTagConfigsAsync(List, boolean, boolean)} became {@code getTagConfigsAsync(TagConfigQuery)}
     * in 2027; that class is not in the 8.3 SDK this is built against, so the 2027 call is made by
     * reflection, only where the 8.3 method is missing.
     */
    static CompletableFuture<List<TagConfigurationModel>> readConfigs(TagProvider provider, List<TagPath> paths)
            throws ReflectiveOperationException {
        try {
            return provider.getTagConfigsAsync(paths, true, true);
        } catch (NoSuchMethodError | AbstractMethodError e) {
            return byQuery(provider, paths);
        }
    }

    @SuppressWarnings("unchecked")
    private static CompletableFuture<List<TagConfigurationModel>> byQuery(TagProvider provider, List<TagPath> paths)
            throws ReflectiveOperationException {
        Class<?> query = Class.forName("com.inductiveautomation.ignition.common.tags.config.model.TagConfigQuery",
                true, TagProvider.class.getClassLoader());
        Object b = query.getMethod("builder").invoke(null);
        b.getClass().getMethod("tagPaths", List.class).invoke(b, paths);
        b.getClass().getMethod("recursive", boolean.class).invoke(b, true);
        b.getClass().getMethod("localPropsOnly", boolean.class).invoke(b, true);
        Object q = b.getClass().getMethod("build").invoke(b);
        return (CompletableFuture<List<TagConfigurationModel>>) TagProvider.class
                .getMethod("getTagConfigsAsync", query).invoke(provider, q);
    }

    public static void exportTag(Path projectFolderPath) {
        Path tagFolderPath = projectFolderPath.resolve("tags");
        clearDirectory(tagFolderPath);

        try {
            Files.createDirectories(tagFolderPath);

            for (TagProvider tagProvider : getContext().getTagManager().getTagProviders()) {
                TagPath typesPath = TagPathParser.parse("");
                List<TagPath> tagPaths = new ArrayList<>();
                tagPaths.add(typesPath);

                CompletableFuture<List<TagConfigurationModel>> cfTagModels = readConfigs(tagProvider, tagPaths);
                List<TagConfigurationModel> tModels;
                try {
                    tModels = cfTagModels.get(30, TimeUnit.SECONDS);
                } catch (TimeoutException te) {
                    throw new RuntimeException("Timed out reading tag configuration from provider '"
                            + tagProvider.getName() + "' after 30s.", te);
                }

                JsonObject json = TagUtilities.toJsonObject(tModels.get(0));
                JsonElement sortedJson = JsonUtilities.createDeterministicCopy(json);

                Path newFile = tagFolderPath.resolve(tagProvider.getName() + ".json");

                Files.writeString(newFile, TAG_GSON.toJson(sortedJson));
            }
        } catch (Exception e) {
            logger.error(e.toString(), e);
            throw new RuntimeException(e);
        }
    }
}
