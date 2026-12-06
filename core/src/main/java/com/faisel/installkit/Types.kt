package com.faisel.installkit

import android.content.Intent

enum class Method { AUTO, NORMAL, DEVICE_OWNER, SYSTEM, ROOT, SHIZUKU, DHIZUKU }

enum class PackageFormat { APK, APKS, APKS_BUNDLETOOL, XAPK, APKM, ZIP, SPLIT_FILES }

enum class SplitKind { BASE, FEATURE, ABI, DENSITY, LANGUAGE, OTHER }

enum class Languages { DEVICE, ALL }

enum class PackageSourceType { UNSPECIFIED, OTHER, STORE, LOCAL_FILE, DOWNLOADED_FILE }

enum class Stage { PREPARING, VERIFYING, WRITING, WAITING_FOR_USER, INSTALLING, COPYING_OBB, UNINSTALLING }

enum class InstallError {
    CANCELLED,
    BLOCKED,
    CONFLICT,
    INCOMPATIBLE,
    INVALID,
    STORAGE,
    VERSION_DOWNGRADE,
    SIGNATURE_MISMATCH,
    UNSUPPORTED_FORMAT,
    MULTIPLE_PACKAGES,
    NO_MATCHING_ABI,
    SDK_TOO_LOW,
    HASH_MISMATCH,
    SIGNER_NOT_EXPECTED,
    METHOD_UNAVAILABLE,
    SYSTEM_APP_PROTECTED,
    NOT_INSTALLED,
    OBB_COPY_FAILED,
    IO,
    UNKNOWN,
}

sealed class SplitSelection {
    data class Auto(val languages: Languages = Languages.DEVICE) : SplitSelection()
    data object All : SplitSelection()
    data class Only(val names: Set<String>) : SplitSelection()
}

data class InstallProgress(val stage: Stage, val fraction: Float)

data class SplitInfo(
    val name: String,
    val fileName: String,
    val kind: SplitKind,
    val qualifier: String?,
    val forSplit: String?,
    val size: Long,
    val selected: Boolean,
)

data class PackageDetails(
    val format: PackageFormat,
    val packageName: String,
    val versionCode: Long,
    val versionName: String?,
    val label: String?,
    val minSdk: Int,
    val targetSdk: Int,
    val splits: List<SplitInfo>,
    val obbFiles: List<String>,
    val signers: List<String>,
    val installedVersionCode: Long?,
    val installedSigners: List<String>,
    val totalSize: Long,
    val selectedSize: Long,
    val problems: List<InstallError>,
)

sealed class InstallResult {
    data class Success(
        val packageName: String,
        val method: Method,
        val obbFilesCopied: Int = 0,
    ) : InstallResult()

    data class Failure(
        val error: InstallError,
        val message: String?,
        val method: Method? = null,
        val systemStatus: Int? = null,
        val installed: Boolean = false,
    ) : InstallResult()
}

data class Capabilities(
    val sdkInt: Int,
    val canRequestPackageInstalls: Boolean,
    val isDeviceOwner: Boolean,
    val isProfileOwner: Boolean,
    val hasInstallPermission: Boolean,
    val canUpdateWithoutUserAction: Boolean,
    val backends: Map<Method, Boolean>,
    val autoMethod: Method,
)

data class OrphanResult(
    val packageName: String?,
    val uninstall: Boolean,
    val result: InstallResult,
    val timeMillis: Long,
)

class InstallKitException(val error: InstallError, message: String?) : Exception(message)

class InstallOptions {
    var method: Method = Method.AUTO
    var splits: SplitSelection = SplitSelection.Auto()
    var expectedSha256: String? = null
    var expectedSigners: Set<String> = emptySet()
    var packageSource: PackageSourceType = PackageSourceType.UNSPECIFIED
    var requestUpdateOwnership: Boolean = false
    var allowDowngrade: Boolean = false
    var allowTestOnly: Boolean = false
    var bypassLowTargetSdkBlock: Boolean = false
    var copyObb: Boolean = true
    var notificationLabel: String? = null
    var userActionHandler: ((Intent) -> Unit)? = null
    var onProgress: ((InstallProgress) -> Unit)? = null
}

class UninstallOptions {
    var method: Method = Method.AUTO
    var allowSystemApp: Boolean = false
    var notificationLabel: String? = null
    var userActionHandler: ((Intent) -> Unit)? = null
}
