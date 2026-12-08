package org.edu_sharing.rendering.modules

import org.edu_sharing.generated.repository.backend.services.rest.client.model.Content
import org.edu_sharing.generated.repository.backend.services.rest.client.model.Node
import org.edu_sharing.generated.repository.backend.services.rest.client.model.NodeRef
import org.edu_sharing.rendering.core.dto.RenderDataResponse
import org.edu_sharing.rendering.core.exception.ObjectTypeNotSupportedException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertSame

class ModuleRegistryTest {

    private fun stubModule(name: String, fallsThrough: Boolean = false, optional: Boolean = false) = object : RenderModule {
        override fun module() = name
        override fun handle(node: Node) = RenderDataResponse(module = name)
        override fun fallsThroughOnLocalContent() = fallsThrough
        override fun isOptionalModule() = optional
    }

    private fun mapperOf(vararg associations: Pair<ModuleTypeDefinition, RenderModule>) =
        object : ModuleTypeMapper {
            override fun moduleTypeAssociations() = associations.toList()
        }

    private val omega = stubModule("OMEGA", fallsThrough = true)
    private val sodix = stubModule("SODIX") // does NOT opt into fall-through
    private val image = stubModule("IMAGE")
    private val jupyterByType = stubModule("JUPYTER_TYPE", optional = true)
    private val jupyterByMime = stubModule("JUPYTER_MIME", optional = true)

    // Filter that mimics repo gating: non-optional modules always allowed, optional modules only if activated.
    private fun onlyActivated(vararg activated: String): (RenderModule) -> Boolean =
        { !it.isOptionalModule() || it.module() in activated }

    private val underTest = ModuleRegistry(
        listOf(
            mapperOf(ModuleTypeDefinition(replicationSource = "DE.FWU") to omega),
            mapperOf(ModuleTypeDefinition(replicationSource = "SODIX") to sodix),
            mapperOf(ModuleTypeDefinition(mimeTypePrefix = "image") to image),
            mapperOf(ModuleTypeDefinition(type = "file-jupyter") to jupyterByType),
            mapperOf(ModuleTypeDefinition(mimeTypePrefix = "application", mimeTypeSuffix = "x-ipynb+json") to jupyterByMime),
        )
    )

    private fun node(
        mediatype: String? = null,
        replicationSource: String? = null,
        mimetype: String = "image/png",
        location: String? = null,
        hash: String? = null,
    ): Node {
        val props = mutableMapOf<String, MutableList<String>>()
        replicationSource?.let { props["ccm:replicationsource"] = mutableListOf(it) }
        location?.let { props["cclom:location"] = mutableListOf(it) }
        val n = Node().mimetype(mimetype).properties(props)
        mediatype?.let { n.mediatype(it) }
        hash?.let { n.content(Content().hash(it)) }
        return n
    }

    @Test
    fun fwuNodeWithLocalContentFallsThroughToMimetypeModule() {
        // local content = no cclom:location AND a content hash present
        val resolved = underTest.getRenderModule<RenderModule>(
            node(replicationSource = "DE.FWU", location = null, hash = "abc123")
        )
        assertSame(image, resolved)
    }

    @Test
    fun fwuNodeWithExternalLocationDoesNotFallThrough() {
        // cclom:location present => not local content => OMEGA handles it
        val resolved = underTest.getRenderModule<RenderModule>(
            node(replicationSource = "DE.FWU", location = "http://external/stream", hash = "abc123")
        )
        assertSame(omega, resolved)
    }

    @Test
    fun fwuNodeWithoutContentHashDoesNotFallThrough() {
        // no content hash => not local content => OMEGA handles it
        val resolved = underTest.getRenderModule<RenderModule>(
            node(replicationSource = "DE.FWU", location = null, hash = null)
        )
        assertSame(omega, resolved)
    }

    @Test
    fun nonOptInReplicationSourceModuleIsNotSkippedOnLocalContent() {
        // SODIX does not opt into fall-through: even with local content it still resolves to SODIX
        val resolved = underTest.getRenderModule<RenderModule>(
            node(replicationSource = "SODIX", location = null, hash = "abc123")
        )
        assertSame(sodix, resolved)
    }

    @Test
    fun unactivatedOptionalModuleIsSkippedAndFallsThroughToNextCandidate() {
        // Node matches JUPYTER_TYPE by mediatype, but the repo has not activated it => skip it
        // and fall through to the mimetype-prefix candidate (IMAGE, non-optional).
        val resolved = underTest.getRenderModule<RenderModule>(
            node(mediatype = "file-jupyter", mimetype = "image/png"),
            onlyActivated() // nothing activated
        )
        assertSame(image, resolved)
    }

    @Test
    fun activatedOptionalModuleStillResolves() {
        // Same node, but JUPYTER_TYPE is activated for the repo => it wins on the type branch.
        val resolved = underTest.getRenderModule<RenderModule>(
            node(mediatype = "file-jupyter", mimetype = "image/png"),
            onlyActivated("JUPYTER_TYPE")
        )
        assertSame(jupyterByType, resolved)
    }

    @Test
    fun optionalModuleWithoutFallbackThrowsWhenNotActivated() {
        // A .ipynb node's only candidate is the optional JUPYTER_MIME (exact mimetype); when not
        // activated it must never match => ObjectTypeNotSupportedException.
        assertThrows<ObjectTypeNotSupportedException> {
            underTest.getRenderModule<RenderModule>(
                node(mimetype = "application/x-ipynb+json"),
                onlyActivated() // nothing activated
            )
        }
    }

    @Test
    fun optionalModuleResolvesByExactMimetypeWhenActivated() {
        val resolved = underTest.getRenderModule<RenderModule>(
            node(mimetype = "application/x-ipynb+json"),
            onlyActivated("JUPYTER_MIME")
        )
        assertSame(jupyterByMime, resolved)
    }

    @Test
    fun defaultFilterResolvesOptionalModuleWithoutGating() {
        // The default (no-arg) overload keeps the previous repo-agnostic behavior for other callers.
        val resolved = underTest.getRenderModule<RenderModule>(
            node(mimetype = "application/x-ipynb+json")
        )
        assertSame(jupyterByMime, resolved)
    }

    // wwwurl needle dispatch

    private fun wwwUrlStub(name: String, needle: String?, optional: Boolean = true) = object : WwwUrlMatchingModule {
        override fun module() = name
        override fun handle(node: Node) = RenderDataResponse(module = name)
        override fun isOptionalModule() = optional
        override fun wwwUrlNeedle(repoId: String) = needle
    }

    private fun registryWith(www: WwwUrlMatchingModule) = ModuleRegistry(
        listOf(mapperOf(ModuleTypeDefinition(mimeTypePrefix = "image") to image)),
        listOf(www)
    )

    private fun linkNode(url: String?, repo: String? = "home"): Node {
        val n = node(mimetype = "image/png")
        url?.let { n.properties!!["ccm:wwwurl"] = mutableListOf(it) }
        repo?.let { n.ref(NodeRef().repo(it)) }
        return n
    }

    @Test
    fun wwwUrlMatchWinsOverStaticMatch() {
        val www = wwwUrlStub("WWW", "unitube.example")
        val registry = registryWith(www)
        assertSame(www, registry.getRenderModule<RenderModule>(linkNode("https://unitube.example/x")))
        assertSame(www, registry.getWwwUrlMatchingModules().single())
    }

    @Test
    fun wwwUrlDispatchFallsThroughWhenFilterRejects() {
        val registry = registryWith(wwwUrlStub("WWW", "unitube.example"))
        assertSame(image, registry.getRenderModule<RenderModule>(linkNode("https://unitube.example/x"), onlyActivated()))
    }

    @Test
    fun wwwUrlDispatchFallsThroughWithoutNeedleUrlOrRef() {
        assertSame(image, registryWith(wwwUrlStub("WWW", null)).getRenderModule<RenderModule>(linkNode("https://unitube.example/x")))
        val registry = registryWith(wwwUrlStub("WWW", "unitube.example"))
        assertSame(image, registry.getRenderModule<RenderModule>(linkNode("https://other.example/x")))
        assertSame(image, registry.getRenderModule<RenderModule>(linkNode(null)))
        assertSame(image, registry.getRenderModule<RenderModule>(linkNode("https://unitube.example/x", repo = null)))
    }

    // SCORM -> eduhtml fallback (legacy ESModule::setModuleByResource)
    private val scorm = stubModule("SCORM", optional = true)
    private val eduHtml = stubModule("EDUHTML", optional = true)
    private val noConversion = stubModule("NOCONVERSION")

    private val fallbackRegistry = ModuleRegistry(
        listOf(
            mapperOf(ModuleTypeDefinition(resourceType = "ADL SCORM") to scorm),
            object : ModuleTypeMapper {
                override fun moduleTypeAssociations() = listOf(ModuleTypeDefinition(resourceType = "eduhtml") to eduHtml)
                override fun fallbackModuleTypeAssociations() =
                    listOf(ModuleTypeDefinition(resourceType = "ADL SCORM") to eduHtml)
            },
            mapperOf(ModuleTypeDefinition(mimeTypePrefix = "application") to noConversion),
        )
    )

    private fun scormNode() = Node().mimetype("application/zip")
        .properties(mutableMapOf("ccm:ccressourcetype" to mutableListOf("ADL SCORM")))

    @Test
    fun scormResolvesToScormWhenActivated() {
        assertSame(scorm, fallbackRegistry.getRenderModule<RenderModule>(scormNode(), onlyActivated("SCORM", "EDUHTML")))
    }

    @Test
    fun scormFallsBackToEduHtmlWhenScormIsNotActivated() {
        assertSame(eduHtml, fallbackRegistry.getRenderModule<RenderModule>(scormNode(), onlyActivated("EDUHTML")))
    }

    @Test
    fun scormFallsThroughToMimetypeWhenNeitherIsActivated() {
        assertSame(noConversion, fallbackRegistry.getRenderModule<RenderModule>(scormNode(), onlyActivated()))
    }

    @Test
    fun fallbackWithoutResourceTypeIsRejected() {
        assertThrows<IllegalArgumentException> {
            ModuleRegistry(listOf(object : ModuleTypeMapper {
                override fun moduleTypeAssociations() = emptyList<Pair<ModuleTypeDefinition, RenderModule>>()
                override fun fallbackModuleTypeAssociations() =
                    listOf(ModuleTypeDefinition(mimeTypePrefix = "application") to eduHtml)
            }))
        }
    }
}
