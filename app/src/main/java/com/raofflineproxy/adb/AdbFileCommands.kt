package com.raofflineproxy.adb

import com.raofflineproxy.BuildConfig
import com.raofflineproxy.ui.Emulator

private val PACKAGE_NAME_PATTERN = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")
private const val DOLPHIN_HARDCORE_LINE = "^[[:space:]]*HardcoreEnabled[[:space:]]*=[[:space:]]*true"
private const val PPSSPP_INI_SUFFIX = "PSP/SYSTEM/ppsspp.ini"
private const val PPSSPP_SEARCH_DEPTH = 6
private const val MAX_PPSSPP_PATH_LENGTH = 512
private const val MAX_PPSSPP_PATH_SEGMENTS = 12
private val STORAGE_ROOT_PATTERN = Regex("""^/storage/(emulated/0|[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4})/(.+)$""")
private val GAME_SETTINGS_NAME_PATTERN = Regex("""^[A-Za-z0-9_\-][A-Za-z0-9_.\-]{0,79}\.[Ii][Nn][Ii]$""")
private val APK_PATH_PATTERN = Regex("""^/data/app/[A-Za-z0-9._~=+\-]+(/[A-Za-z0-9._~=+\-]+)?/base\.apk$""")
internal const val HELPER_PROCESS_NAME = "raop_helper"
internal const val HELPER_DIR = "/data/local/tmp/raofflineproxy"
internal const val HELPER_KEY_PATH = "$HELPER_DIR/helper.key"
private const val WRITE_SECURE_SETTINGS = "android.permission.WRITE_SECURE_SETTINGS"

internal enum class AdbConfigFile(
    val emulator: Emulator,
    val relativePath: String,
    val backupName: String
) {
    RetroArch(Emulator.RetroArch, "retroarch.cfg", "retroarch.raofflineproxy.cfg"),
    Dolphin(Emulator.Dolphin, "Config/RetroAchievements.ini", "RetroAchievements.raofflineproxy.ini"),
    Ppsspp(Emulator.Ppsspp, "PSP/SYSTEM/ppsspp.ini", "ppsspp.raofflineproxy.ini");

    companion object {
        fun of(emulator: Emulator): AdbConfigFile? = entries.firstOrNull { it.emulator == emulator }
    }
}

internal sealed class AdbTargetSpec {
    abstract fun toTarget(): AdbFileTarget

    data class Config(val file: AdbConfigFile, val packageName: String) : AdbTargetSpec() {
        override fun toTarget() = AdbFileTarget.config(file, packageName)
    }

    data class Ppsspp(val packageName: String, val iniPath: String) : AdbTargetSpec() {
        override fun toTarget() = AdbFileTarget.ppsspp(packageName, iniPath)
    }

    data class DolphinGameSettings(val packageName: String, val fileName: String) : AdbTargetSpec() {
        override fun toTarget() = AdbFileTarget.dolphinGameSettings(packageName, fileName)
    }
}

internal class AdbFileTarget private constructor(
    val spec: AdbTargetSpec,
    val packageName: String,
    val path: String,
    val backupPath: String?,
    val isCustomPath: Boolean = false
) {
    val tempPath: String get() = "$path.raofflineproxy-tmp"

    override fun equals(other: Any?): Boolean = other is AdbFileTarget && other.spec == spec

    override fun hashCode(): Int = spec.hashCode()

    companion object {
        fun config(file: AdbConfigFile, packageName: String): AdbFileTarget {
            requireAllowedPackage(packageName, file.emulator)
            val path = "${filesDir(packageName)}/${file.relativePath}"
            val backup = "${path.substringBeforeLast('/')}/${file.backupName}"
            return AdbFileTarget(AdbTargetSpec.Config(file, packageName), packageName, path, backup)
        }

        fun ppsspp(packageName: String, iniPath: String): AdbFileTarget {
            requireAllowedPackage(packageName, Emulator.Ppsspp)
            require(isValidPpssppIniPath(iniPath)) { "Invalid PPSSPP settings path" }
            val backup = "${iniPath.substringBeforeLast('/')}/${AdbConfigFile.Ppsspp.backupName}"
            return AdbFileTarget(AdbTargetSpec.Ppsspp(packageName, iniPath), packageName, iniPath, backup, isCustomPath = true)
        }

        fun dolphinGameSettings(packageName: String, fileName: String): AdbFileTarget {
            requireAllowedPackage(packageName, Emulator.Dolphin)
            require(isValidGameSettingsName(fileName)) { "Invalid game settings file name" }
            val path = "${dolphinGameSettingsDir(packageName)}/$fileName"
            return AdbFileTarget(AdbTargetSpec.DolphinGameSettings(packageName, fileName), packageName, path, null)
        }
    }
}

internal fun isValidApkPath(path: String): Boolean = APK_PATH_PATTERN.matches(path) && ".." !in path

internal fun isValidGameSettingsName(name: String): Boolean = GAME_SETTINGS_NAME_PATTERN.matches(name)

internal fun isValidPpssppIniPath(path: String): Boolean {
    if (path.length > MAX_PPSSPP_PATH_LENGTH || path.any { it < ' ' }) return false
    val rest = STORAGE_ROOT_PATTERN.matchEntire(path)?.groupValues?.get(2) ?: return false
    if (!rest.endsWith(PPSSPP_INI_SUFFIX)) return false
    val segments = rest.split('/')
    if (segments.size > MAX_PPSSPP_PATH_SEGMENTS) return false
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
    return !segments.first().equals("Android", ignoreCase = true)
}

internal fun ppssppIniPathsForFolder(folder: String): List<String> {
    val base = folder.trimEnd('/')
    return listOf("$base/$PPSSPP_INI_SUFFIX", "${base.substringBeforeLast('/')}/$PPSSPP_INI_SUFFIX")
        .filter { base.endsWith("/PSP") || it.startsWith("$base/") }
        .filter(::isValidPpssppIniPath)
        .distinct()
}

internal fun storagePathFromTreeDocumentId(documentId: String): String? {
    val volume = documentId.substringBefore(':', "")
    val relative = documentId.substringAfter(':', "").trim('/')
    val root = when {
        volume == "primary" -> "/storage/emulated/0"
        Regex("""^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$""").matches(volume) -> "/storage/$volume"
        else -> return null
    }
    return if (relative.isEmpty()) root else "$root/$relative"
}

internal fun parsePpssppSearchResults(output: String): List<String> =
    output.lines().map(String::trim).filter(::isValidPpssppIniPath).distinct()

internal fun parseDolphinGameSettingsListing(packageName: String, output: String): List<String> {
    val prefix = dolphinGameSettingsDir(packageName) + "/"
    return output.lines()
        .map(String::trim)
        .filter { it.startsWith(prefix) }
        .map { it.removePrefix(prefix) }
        .filter(::isValidGameSettingsName)
        .distinct()
}

private fun requireAllowedPackage(packageName: String, emulator: Emulator) {
    require(packageName in emulator.packageCandidates) { "Package not allowed: $packageName" }
    require(PACKAGE_NAME_PATTERN.matches(packageName)) { "Invalid package name: $packageName" }
}

private fun filesDir(packageName: String) = "/storage/emulated/0/Android/data/$packageName/files"

private fun dolphinGameSettingsDir(packageName: String) = "${filesDir(packageName)}/GameSettings"

internal sealed class AdbFileCommand {
    abstract fun render(): String

    data class IsRunning(val target: AdbFileTarget) : AdbFileCommand() {
        override fun render() = "pidof ${quote(target.packageName)}"
    }

    data class Exists(val target: AdbFileTarget) : AdbFileCommand() {
        override fun render() = "test -f ${quote(target.path)}"
    }

    data class EnsureBackup(val target: AdbFileTarget) : AdbFileCommand() {
        override fun render(): String {
            val backup = quote(requireNotNull(target.backupPath))
            return "test -e $backup || cat ${quote(target.path)} > $backup"
        }
    }

    data class Read(val target: AdbFileTarget) : AdbFileCommand() {
        override fun render() = "cat ${quote(target.path)}"
    }

    data class WriteTemp(val target: AdbFileTarget) : AdbFileCommand() {
        override fun render() = "cat > ${quote(target.tempPath)}"
    }

    data class ReadTemp(val target: AdbFileTarget) : AdbFileCommand() {
        override fun render() = "cat ${quote(target.tempPath)}"
    }

    /** Does nothing without the temp file: a repeated `cat missing > config` would empty the config.
     *  The caller reads the file back. */
    data class CommitTemp(val target: AdbFileTarget) : AdbFileCommand() {
        override fun render(): String {
            val temp = quote(target.tempPath)
            return "[ ! -e $temp ] || { cat $temp > ${quote(target.path)} && rm -f $temp; }"
        }
    }

    data class RemoveTemp(val target: AdbFileTarget) : AdbFileCommand() {
        override fun render() = "rm -f ${quote(target.tempPath)}"
    }

    data class FindDolphinHardcoreGameSettings(val packageName: String) : AdbFileCommand() {
        init {
            requireAllowedPackage(packageName, Emulator.Dolphin)
        }

        override fun render(): String {
            val dir = quote(dolphinGameSettingsDir(packageName))
            return "if [ -d $dir ]; then grep -r -l -i -E ${quote(DOLPHIN_HARDCORE_LINE)} $dir; [ \$? -le 1 ]; fi"
        }
    }

    data object FindPpssppIni : AdbFileCommand() {
        override fun render(): String {
            val search = "find \"\$s\" -maxdepth $PPSSPP_SEARCH_DEPTH -path \"\$s/Android\" -prune -o " +
                "-path ${quote("*/$PPSSPP_INI_SUFFIX")} -type f -print 2>/dev/null"
            return "for s in /storage/emulated/0 /storage/*; do " +
                "case \"\$s\" in /storage/emulated|/storage/self) continue;; esac; " +
                "[ -d \"\$s\" ] && $search; done; true"
        }
    }

    /** Run over ADB only, never by the helper: stops an older helper, then starts the helper detached
     *  from the ADB session, with the key from stdin in a file only the shell user can read. The old
     *  helper is found by pidof, because its thread name is "main" and pkill -x does not see it. */
    data class StartHelper(val apkPath: String, val port: Int, val mainClass: String) : AdbFileCommand() {
        init {
            require(isValidApkPath(apkPath)) { "Invalid APK path" }
            require(port in 1024..65535) { "Invalid port" }
            require(Regex("""^[A-Za-z0-9_.$]+$""").matches(mainClass)) { "Invalid class name" }
        }

        override fun render(): String =
            "umask 077; kill \$(pidof $HELPER_PROCESS_NAME) 2>/dev/null; mkdir -p $HELPER_DIR && cat > $HELPER_KEY_PATH && " +
                "(CLASSPATH=${quote(apkPath)} setsid app_process /system/bin --nice-name=$HELPER_PROCESS_NAME " +
                "${quote(mainClass)} $port </dev/null >/dev/null 2>&1 &)"
    }

    /** Run over ADB only, never by the helper: lets the app turn on Wireless debugging by itself
     *  after a restart. Only this app's own package, no parameters. */
    data object GrantSecureSettings : AdbFileCommand() {
        override fun render() = "pm grant ${quote(ownPackage())} $WRITE_SECURE_SETTINGS"
    }

    /** Undoes [GrantSecureSettings] when the user turns the switch off. */
    data object RevokeSecureSettings : AdbFileCommand() {
        override fun render() = "pm revoke ${quote(ownPackage())} $WRITE_SECURE_SETTINGS"
    }

    /** Run over ADB only, never by the helper: turns Wireless debugging off again after [RevokeSecureSettings]
     *  took the app's own way to do it. Ends the ADB connection it runs on. */
    data object TurnOffWirelessDebugging : AdbFileCommand() {
        override fun render() = "settings put global adb_wifi_enabled 0"
    }

    companion object {
        private fun ownPackage(): String = BuildConfig.APPLICATION_ID.also {
            require(PACKAGE_NAME_PATTERN.matches(it)) { "Invalid package name" }
        }

        fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    }
}

internal fun interface RestrictedAdbShell {
    fun run(command: AdbFileCommand, stdin: ByteArray?): ShellResult
}

internal fun isValidPairingCode(code: String): Boolean = Regex("""^\d{6}$""").matches(code.trim())
