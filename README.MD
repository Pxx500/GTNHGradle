# GTNH Gradle plugin

This plugin is the container for most of our shared buildscript logic for all GTNH mods and some other 1.7.10 mods.
The original buildscript grew to hundreds of lines of Groovy code, using this plugin we can use regular Java classes to compartmentalize that logic and make it easier to extend and update.

See the [javadoc](https://www.gtnewhorizons.com/GTNHGradle/?version=master) - the entrypoint is the [plugin extension class](https://www.gtnewhorizons.com/GTNHGradle/master/javadoc/com/gtnewhorizons/gtnhgradle/GTNHGradlePlugin.GTNHExtension.html).

## Navigating the source code

The entrypoint for the plugin is in the [GTNHGradlePlugin](src/main/java/com/gtnewhorizons/gtnhgradle/GTNHGradlePlugin.java) class.
The main plugin class applies the plugin dependencies of GTNHGradle, including RFG, Maven publishing and the Download task,
and then registers the `gtnhGradle` extension object which can be used to activate individual modules of this plugin.

`test` tests make sure that applying the plugin works correctly in a simple Gradle setup.
Bulk of the testing is done in `functionalTest` which uses [Gradle TestKit](https://docs.gradle.org/8.1.1/userguide/test_kit.html) to test entire workflows in sandboxed Gradle environments.

## Running against the complete modpack

Build and run the current mod in a full GTNH client with:

```shell
./gradlew runFullPack
```

Or start a full dedicated server with:

```shell
./gradlew runFullPackServer
```

FullPack uses Java 17 by default. To select JetBrains Runtime 17, 21 or 25, pass `-PfullPackJbr=<version>`
to either task or to `prepareFullPackClientLaunch`. For structural class redefinition on JBR 25, run

```shell
./gradlew runFullPack -PfullPackJbr=25 --mcJvmArgs=-XX:+AllowEnhancedClassRedefinition
./gradlew runFullPackServer -PfullPackJbr=25 --mcJvmArgs=-XX:+AllowEnhancedClassRedefinition
```

The selection affects the game JVM only. It leaves `runtimeMods` and `-PrunDir` unchanged.

`runFullPack` runs `prepareFullPackClient` automatically. Downloaded files are shared between projects under
`<GRADLE_USER_HOME>/caches/gtnh/fullpack`.
Each game directory has private copies of installed files so changes cannot affect the shared downloads.
Each checkout reuses an idle installation for the same manifest and side. Rebuilding the mod updates its JAR
and local dependencies in place. A concurrent launch gets a separate installation while the first is busy.
Server installations have independent worlds. The next ordinary launch uses the first available installation.
Client worlds are stored in `run/fullpack/saves` in the current checkout and shared between its full-pack runs.
Don't open the same world in two clients at once.
Manifest downloads make up to five attempts with complete-download deadlines of
1, 2, 3, 4 and 5 seconds. An unsuccessful attempt is cancelled before the next
attempt starts. Exhausting the attempts fails preparation with the last cause.
`fullPack.manifestUrl` and manifest assets also accept `file:` URLs for local manifests and archives.
On the first client run, GTNHGradle creates `<GRADLE_USER_HOME>/gtnh/fullpack/options.txt` with Quake Pro FOV,
GUI scale 2, music at 10%, weather at 0%, and master volume at 50%. Edit or remove lines in that file to choose
which settings `runFullPack` applies at each start. Other options stay as they are.
`runFullPackServer` likewise runs `prepareFullPackServer`; it does not accept Minecraft's EULA for you.
Set `fullPack.cleanServerRuntime` to `true` for automated runs that need a fresh server directory. Normal runs reuse the EULA, world, and server configuration.

Each standard FullPack preparation checks both client and server installations. An idle installation can be
removed 24 hours after its last use. Running builds hold a lock and refresh the timestamp when they finish.
Cleanup skips worlds, backups, screenshots and unrecognized links. It detaches the client saves link without
deleting the checkout's worlds. Servers are retained if any file outside `mods` was modified after installation.
At most once a day, the installer removes shared downloads it hasn't accessed for more than seven days.
Reusing an installed pack may not read the downloads. Missing assets are downloaded again when needed.

Project-based installations and older servers without usage timestamps require a separate check. Close games and builds using older
plugin versions, then run `./gradlew cleanOldFullPackRuns` to preview candidates across the shared cache.
The task skips recently modified installations and checks for game data. For older packs it estimates installation
time from the `mods` directory. Review the paths and back up any custom files before running
`./gradlew cleanOldFullPackRuns --apply`, which rechecks the cache and deletes eligible installations.

Launchers can pass `-PrunDir=<absolute game directory>` to select their own runtime directory.
FullPack prepares the pack directly in that new or empty directory, without linking the checkout's saves.
The caller owns its cleanup. Standard `runClient` and `runServer` tasks also respect `runDir`, leaving input
snapshots and cleanup to the caller instead of allocating another instance.
Clients launched with `runDir` disable the GTNH exit confirmation in their own configuration so they can shut down unattended.
FullPack run tasks expose a `runtimeMods` file collection for additional production mod JARs.

Launchers that start multiple offline clients can prepare their common inputs once:

```shell
./gradlew prepareFullPackClientLaunch -PrunDir=/absolute/path/to/template -PhorizonQaClientLaunchFile=/absolute/path/to/launch/client.json
```

Use a fresh template directory and an absolute launch file path in a new directory outside the template.
This task exposes the same `runtimeMods` collection as `runFullPack`.
It prepares the game files and writes the requested launch file with `javaExecutable`, `jvmArgs`,
`classpath`, `mainClass` and `args`. The classpath and native library copies sit beside the JSON.

For each client, copy the template to its own game directory.
Start Java there with the JVM arguments, `-cp` and the classpath joined with the platform path separator,
then the main class and game arguments. Replace the value of `--gameDir` with that client's directory.
Set `--username`, `--uuid` and session-specific JVM arguments per client as needed.
Use a Java argument file on Windows when the command line is too long.
Keep the template and shared Minecraft assets available until all clients exit. The caller owns
the client directories, processes and cleanup.

### Using this fork in a mod repository

Clone this repository, then run:

```powershell
.\install-local-fork.ps1
```

The installer publishes the checked-out commit to `<GRADLE_USER_HOME>/pxx500-gtnhgradle` and makes every local project using GTNHGradle use that version without changing their files. Run it again after updating the clone. The checkout must be clean and include the currently installed commit. If the installer cannot verify that history, fetch or integrate the active revision before retrying. The previous init script is saved beside the active file with a `.backup` suffix.

To test uncommitted fork changes in a mod, set `PXX500_GTNHGRADLE_PATH` to the fork checkout for that build. Gradle then compiles the fork as an included build with the Gradle version of the mod, which must be 9.7 or newer. Do not run several such builds of the same checkout at once, because they share its build directory.

To test a local dependency, publish it to Maven Local:

```shell
./gradlew publishToMavenLocal
```

Then use that version in the project and enable Maven Local overrides:

```kotlin
repositories {
    mavenLocal()
}

dependencies {
    api("com.github.GTNewHorizons:OtherMod:1.2.3-local:dev")
}

fullPack {
    preferMavenLocal.set(true)
}
```

## Updating from the previous buildscript

0. Make sure you're on the latest `master` commit and you pulled the recent repository changes ;-)
1. Copy over the `gradle/` directory and `build.gradle`, `gradlew` and `gradlew.bat` files from ExampleMod1.7.10 to the mod folder.
2. Update `settings.gradle` `pluginManagement{}` and `plugins{}` block to the following: (keep the old blowdryerSetup as-is)
   ```groovy
    pluginManagement {
        repositories {
            maven {
                // RetroFuturaGradle
                name "GTNH Maven"
                url "https://nexus.gtnewhorizons.com/repository/public/"
                mavenContent {
                    includeGroup("com.gtnewhorizons")
                    includeGroupByRegex("com\\.gtnewhorizons\\..+")
                }
            }
            gradlePluginPortal()
            mavenCentral()
            mavenLocal()
        }
    }

    plugins {
        id 'com.gtnewhorizons.gtnhsettingsconvention' version '1.0.7'
    }
   ```
3. Run the automated migration while temporarily ignoring the new blowdryer setup with `./gradlew updateBuildscript -Pgtnh.settings.blowdryerTag=MIGRATION-MAGIC`
4. Check the updated files for any obvious mistakes
5. Commit

## Using `mcmod.info` in build scripts

The `processMcmodInfo` task expands the main resources' `mcmod.info` into a folder of its own, so that a new version doesn't make `processResources` copy every resource again.
If your build script needs the expanded file, get it from `sourceSets.main.output` instead of `processResources`.
Filters, excludes and other settings you add to `processResources` still work: it then handles `mcmod.info` itself.

## Disabling modules

GTNHGradle uses some hidden [properties](src/main/java/com/gtnewhorizons/gtnhgradle/PropertiesConfiguration.java) to disable full modules of the plugin.
Not every combination of toggles is supported, but here are a couple useful ones for non-GTNH projects:
```properties

# Disable git-based version detection, make sure to set project.version to a sensible value yourself
gtnh.modules.gitVersion = false

# Disable all GTNH code style checks (like Spotless autoformatting, the wildcard import check, and any future additions)
gtnh.modules.codeStyle = false

# Disables lwjgl3ify-based utilities for working with and running with modern Java versions
gtnh.modules.modernJava = false

```

Run `./gradlew propertiesHelp` to list all the available properties along with their descriptions.
