package com.gtnewhorizons.gtnhgradle.fullpack;

import java.io.IOException;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.options.Option;
import org.gradle.work.DisableCachingByDefault;

/** Inspects old installations outside automatic runtime retention. */
@DisableCachingByDefault(because = "The cache is shared with other builds")
public abstract class CleanOldFullPackRunsTask extends DefaultTask {

    @Internal
    public abstract DirectoryProperty getCacheDirectory();

    @Input
    @Optional
    @Option(option = "apply", description = "Remove eligible installations instead of listing them")
    public abstract Property<Boolean> getApply();

    @TaskAction
    public void clean() throws IOException {
        FullPackCacheCleanup.cleanOldRuns(
            getCacheDirectory().get()
                .getAsFile()
                .toPath(),
            getApply().getOrElse(false),
            getLogger()::lifecycle);
    }
}
