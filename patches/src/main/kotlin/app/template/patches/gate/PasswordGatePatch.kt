package app.template.patches.gate

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.classDefByOrNull
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.stringOption
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import org.w3c.dom.Element

private const val EXTENSION_CLASS = "Lapp/template/extension/gate/AppGate;"

private fun escapeSmali(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

@Suppress("unused")
val passwordGatePatch = patch(
    name = "Password gate",
    description = "Remote Google Apps Script password lock with per-device UUID tracking and offline grace timer.",
    default = false,
) {
    extendWith("extensions/extension.mpe")

    val webAppUrl by stringOption(
        key = "webAppUrl",
        default = "",
        title = "Apps Script Web App URL",
        description = "Your deployed Google Apps Script URL ending in /exec.",
        required = true,
    )

    val apiSecret by stringOption(
        key = "apiSecret",
        default = "",
        title = "API Secret",
        description = "Must match API_Secret in the Settings tab of your Google Sheet.",
        required = true,
    )

    execute {
        val cleanUrl = webAppUrl?.trim()
            ?.takeIf { it.startsWith("https://") }
            ?: throw PatchException("Invalid or empty Apps Script Web App URL. Open Password gate options and paste your https://.../exec URL.")

        val cleanSecret = apiSecret?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw PatchException("API Secret cannot be empty. Open Password gate options and enter your API_Secret.")

        // 1. Bake URL and secret into AppGate's static getter stubs
        val gateClass = mutableClassDefBy(EXTENSION_CLASS)

        gateClass.methods.first { it.name == "getApiUrl" }.addInstructions(
            0,
            """
                const-string v0, "${escapeSmali(cleanUrl)}"
                return-object v0
            """.trimIndent(),
        )

        gateClass.methods.first { it.name == "getApiSecret" }.addInstructions(
            0,
            """
                const-string v0, "${escapeSmali(cleanSecret)}"
                return-object v0
            """.trimIndent(),
        )

        // 2. Find the APK's custom Application class from AndroidManifest.xml
        var appClassName: String? = null
        document("AndroidManifest.xml").use { doc ->
            val manifest = doc.documentElement
            val pkg = manifest.getAttribute("package").trim()
            val appElement = doc.getElementsByTagName("application").item(0) as? Element
                ?: throw PatchException("AndroidManifest.xml does not contain an application element.")

            val rawName = appElement.getAttribute("android:name").trim()
            if (rawName.isNotEmpty()) {
                appClassName = when {
                    rawName.startsWith(".") -> "$pkg$rawName"
                    !rawName.contains(".") -> "$pkg.$rawName"
                    else -> rawName
                }
            }
        }

        val startDescriptor = appClassName
            ?.let { "L${it.replace('.', '/')};" }
            ?: throw PatchException("This APK does not declare a custom android:name Application class.")

        // 3. Walk up the hierarchy until we find the concrete onCreate()V method
        var currentType: String? = startDescriptor
        var hookClassType: String? = null
        while (
            currentType != null &&
            currentType != "Landroid/app/Application;" &&
            currentType != "Ljava/lang/Object;"
        ) {
            val classDef = classDefByOrNull(currentType) ?: break
            val hasOnCreate = classDef.methods.any { method ->
                method.name == "onCreate" &&
                    method.parameterTypes.isEmpty() &&
                    method.returnType == "V" &&
                    method.implementation != null
            }
            if (hasOnCreate) {
                hookClassType = currentType
                break
            }
            currentType = classDef.superclass
        }

        val resolvedType = hookClassType
            ?: throw PatchException("Could not find Application.onCreate() starting from $startDescriptor.")

        // 4. Inject AppGate.install(this) immediately after super.onCreate()
        val onCreateMethod = mutableClassDefBy(resolvedType).methods.first { method ->
            method.name == "onCreate" &&
                method.parameterTypes.isEmpty() &&
                method.returnType == "V"
        }

        val instructions = onCreateMethod.implementation?.instructions
            ?: throw PatchException("$resolvedType->onCreate()V has no bytecode body.")

        val superOnCreateIndex = instructions.indexOfFirst { insn ->
            (insn.opcode == Opcode.INVOKE_SUPER || insn.opcode == Opcode.INVOKE_SUPER_RANGE) &&
                ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.name == "onCreate"
        }
        val insertIndex = if (superOnCreateIndex >= 0) superOnCreateIndex + 1 else 0

        onCreateMethod.addInstructions(
            insertIndex,
            "invoke-static { p0 }, $EXTENSION_CLASS->install(Landroid/app/Application;)V",
        )
    }
}
