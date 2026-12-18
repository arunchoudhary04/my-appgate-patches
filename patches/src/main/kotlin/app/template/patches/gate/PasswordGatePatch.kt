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
import java.security.MessageDigest

private const val EXTENSION_CLASS = "Lapp/template/extension/gate/AppGate;"
private val SHA256_HEX_REGEX = Regex("^[0-9a-fA-F]{64}$")

private fun sha256Hex(text: String): String {
    val digits = "0123456789abcdef"
    val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val v = b.toInt() and 0xff
        sb.append(digits[v ushr 4])
        sb.append(digits[v and 0x0f])
    }
    return sb.toString()
}

@Suppress("unused")
val passwordGatePatch = patch(
    name = "Password gate",
    description = "Requires a password on first launch before the app can be used.",
    default = false,
) {
    extendWith("extensions/extension.mpe")

    val password by stringOption(
        key = "password",
        default = "",
        title = "Lock password (or 64-char SHA-256 hash)",
        description = "Enter a plain password (hashed to SHA-256 automatically during patching) or paste a 64-character SHA-256 hex hash.",
        required = true,
    )

    execute {
        val rawInput = password?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: throw PatchException("Password option cannot be empty. Open patch options and set a password.")

        val targetHash = if (SHA256_HEX_REGEX.matches(rawInput)) {
            rawInput.lowercase()
        } else {
            sha256Hex(rawInput)
        }

        // 1. Read the app's custom Application class from AndroidManifest.xml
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

        // 2. Walk up the class hierarchy until we find the concrete onCreate()V implementation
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

        // 3. Inject AppGate.install(this, targetHash) right after super.onCreate()
        val onCreateMethod = mutableClassDefBy(resolvedType).methods.first { method ->
            method.name == "onCreate" &&
                method.parameterTypes.isEmpty() &&
                method.returnType == "V"
        }

        val instructions = onCreateMethod.implementation?.instructions
            ?: throw PatchException("$resolvedType->onCreate()V has no bytecode body.")

        val superOnCreateIndex = instructions.indexOfFirst { insn ->
            insn.opcode == Opcode.INVOKE_SUPER &&
                ((insn as? ReferenceInstruction)?.reference as? MethodReference)?.name == "onCreate"
        }
        val insertIndex = if (superOnCreateIndex >= 0) superOnCreateIndex + 1 else 0

        onCreateMethod.addInstructions(
            insertIndex,
            """
                const-string t0, "$targetHash"
                invoke-static { p0, t0 }, $EXTENSION_CLASS->install(Landroid/app/Application;Ljava/lang/String;)V
            """.trimIndent(),
        )
    }
}
