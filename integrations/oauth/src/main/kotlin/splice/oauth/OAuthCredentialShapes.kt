// NEW: resolves a credential shape by auth kind from the provider modules' ServiceLoader registrations,
// keeping :integrations-oauth free of concrete provider imports.
package splice.oauth

import splice.upstream.credentials.CredentialShape
import splice.upstream.credentials.CredentialShapeProvider
import splice.upstream.credentials.CredentialShapeSource
import java.util.ServiceLoader

internal class OAuthCredentialShapes : CredentialShapeSource {
    private val shapes: Map<String, CredentialShape> by lazy {
        ServiceLoader.load(CredentialShapeProvider::class.java, OAuthCredentialShapes::class.java.classLoader)
            .associate { it.kind to it.shape() }
    }

    override fun shapeFor(kind: String): CredentialShape? = shapes[kind]
}
