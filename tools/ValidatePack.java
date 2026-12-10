import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import com.google.gson.*;
import com.mojang.serialization.JsonOps;
import com.mojang.blaze3d.pipeline.GlslCompiler;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.blaze3d.pipeline.ShaderSource.CachedIncludeSource;
import com.mojang.renderpearl.api.device.*;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import net.minecraft.resources.Identifier;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.PostChainConfig;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.pipeline.variant.ParticleRenderPipelineVariant;
import net.minecraft.server.packs.metadata.pack.PackFormat;
import net.minecraft.server.packs.PackType;
import static org.lwjgl.util.spvc.Spvc.SPVC_RESOURCE_TYPE_SUBPASS_INPUT;

public class ValidatePack {
    static ZipFile pack, vanilla;
    static Map<String, Set<String>> samplers = new HashMap<>();
    static int failures = 0;
    static String read(String path) throws Exception {
        ZipFile z = pack.getEntry(path) != null ? pack : vanilla;
        var entry = z.getEntry(path);
        if (entry == null) throw new IllegalArgumentException("Missing resource: " + path);
        return new String(z.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8);
    }
    static String shaderPath(String id, String ext) {
        var i = Identifier.parse(id);
        return "assets/" + i.getNamespace() + "/shaders/" + i.getPath() + ext;
    }
    static void fail(String text) { failures++; System.out.println("FAIL " + text); }
    static DeviceInfo vulkan(boolean explicitDepth) {
        return new DeviceInfo("Offline validator", "", "", true, "Vulkan", 0, null,
                new DeviceFeatures(false, false, true, false, false, false, false, false, false),
                Set.of(), new HintsAndWorkarounds(false, false, explicitDepth, false), DeviceType.OTHER);
    }

    private static final ShaderSource SOURCES = new ShaderSource() {
        private final Map<Identifier, CachedIncludeSource> includes = new HashMap<>();

        @Override public String getShader(Identifier id, ShaderType type) {
            try {
                return read(shaderPath(id.toString(), type == ShaderType.VERTEX ? ".vsh" : ".fsh"));
            } catch (Exception e) {
                throw new IllegalArgumentException(e);
            }
        }

        @Override public CachedIncludeSource getInclude(Identifier id) {
            return includes.computeIfAbsent(id, key -> {
                try {
                    return CachedIncludeSource.create(key, read("assets/" + key.getNamespace() + "/shaders/include/" + key.getPath()));
                } catch (Exception e) {
                    return CachedIncludeSource.createError(e.toString());
                }
            });
        }

        @Override public void close() {
            includes.values().forEach(CachedIncludeSource::close);
        }
    };

    static SPIRVModule compile(GlslCompiler compiler, String path, ShaderType type,
                               ShaderDefines defines, boolean explicitDepth) throws Exception {
        ByteBuffer bytes = compiler.compileToSpv(path, read(path), type, defines, SOURCES, vulkan(explicitDepth));
        return new SPIRVModule(path, bytes, type, "main");
    }

    public static void main(String[] args) throws Exception {
        pack = new ZipFile(args[0]); vanilla = new ZipFile(args[1]);
        try (GlslCompiler compiler = new GlslCompiler(); SOURCES) {
            validate(compiler);
        } finally {
            pack.close(); vanilla.close();
        }
        System.exit(failures == 0 ? 0 : 1);
    }

    static void validate(GlslCompiler compiler) throws Exception {
        Set<String> shaderPaths = new TreeSet<>();
        List<Map.Entry<String, JsonObject>> configs = new ArrayList<>();
        var entries = pack.entries();
        while (entries.hasMoreElements()) {
            String path = entries.nextElement().getName();
            if (path.endsWith(".fsh") || path.endsWith(".vsh")) shaderPaths.add(path);
            if (path.contains("/post_effect/") && path.endsWith(".json")) {
                JsonObject json = JsonParser.parseString(read(path)).getAsJsonObject();
                configs.add(Map.entry(path, json));
                var decoded = PostChainConfig.CODEC.parse(JsonOps.INSTANCE, json);
                if (decoded.error().isPresent()) fail(path + ": " + decoded.error().get());
                for (var elem : json.getAsJsonArray("passes")) {
                    var pass = elem.getAsJsonObject();
                    shaderPaths.add(shaderPath(pass.get("vertex_shader").getAsString(), ".vsh"));
                    shaderPaths.add(shaderPath(pass.get("fragment_shader").getAsString(), ".fsh"));
                }
            }
        }
        System.out.println("POST_CHAIN_JSONS " + configs.size());
        var metadata = PackFormat.packCodec(PackType.CLIENT_RESOURCES).codec().parse(JsonOps.INSTANCE, JsonParser.parseString(read("pack.mcmeta")).getAsJsonObject().get("pack"));
        if (metadata.error().isPresent()) fail("pack.mcmeta: " + metadata.error().get());
        else System.out.println("PACK_FORMAT " + metadata.result().get());
        int compiled = 0;
        for (String path : shaderPaths) {
            boolean vertex = path.endsWith(".vsh");
            try (SPIRVModule module = compile(compiler, path, vertex ? ShaderType.VERTEX : ShaderType.FRAGMENT, ShaderDefines.EMPTY, false)) {
                Set<String> required = new TreeSet<>();
                for (var descriptor : module.reflect().descriptors())
                    if (descriptor.name().endsWith("Sampler")) required.add(descriptor.name());
                samplers.put(path, required);
                System.out.println("COMPILED " + path + " SAMPLERS " + required);
                compiled++;
            } catch (Exception e) {
                fail(path + ": " + e.getMessage());
            }
        }
        for (var entry : configs) {
            Set<String> targets = new HashSet<>(entry.getValue().getAsJsonObject("targets").keySet());
            var externalTargets = entry.getKey().equals("assets/minecraft/post_effect/entity_outline.json")
                    ? LevelTargetBundle.OUTLINE_TARGETS : LevelTargetBundle.MAIN_TARGETS;
            externalTargets.forEach(id -> targets.add(id.toString()));
            for (var elem : entry.getValue().getAsJsonArray("passes")) {
                var pass = elem.getAsJsonObject();
                String shader = shaderPath(pass.get("fragment_shader").getAsString(), ".fsh");
                Set<String> bound = new TreeSet<>();
                for (var inp : pass.getAsJsonArray("inputs")) {
                    var input = inp.getAsJsonObject();
                    bound.add(input.get("sampler_name").getAsString() + "Sampler");
                    if (input.has("target") && !targets.contains(input.get("target").getAsString())) fail(entry.getKey() + " missing input target " + input.get("target"));
                    if (input.has("location")) {
                        // PostChain.createPass prepends textures/effect/ itself.
                        var location = Identifier.parse(input.get("location").getAsString());
                        String texturePath = "assets/" + location.getNamespace() + "/textures/effect/" + location.getPath() + ".png";
                        ZipFile source = pack.getEntry(texturePath) != null ? pack : vanilla;
                        var textureEntry = source.getEntry(texturePath);
                        if (textureEntry == null) fail(entry.getKey() + " missing external texture " + texturePath);
                        else {
                            try (var stream = source.getInputStream(textureEntry)) {
                                var image = javax.imageio.ImageIO.read(stream);
                                if (image == null) fail(entry.getKey() + " unreadable texture " + texturePath);
                                else if (image.getWidth() != input.get("width").getAsInt() || image.getHeight() != input.get("height").getAsInt())
                                    fail(entry.getKey() + " external texture dimensions disagree with " + texturePath);
                            }
                        }
                    }
                }
                if (!targets.contains(pass.get("output").getAsString())) fail(entry.getKey() + " missing output target");
                if (samplers.containsKey(shader) && !bound.containsAll(samplers.get(shader))) {
                    Set<String> missing = new TreeSet<>(samplers.get(shader)); missing.removeAll(bound);
                    fail(entry.getKey() + " unbound samplers " + missing);
                }
            }
        }
        for (OitStage phase : OitStage.values()) {
            var pipeline = RenderPipelines.particle(new RenderPipelines.ParticleParameters(ParticleRenderPipelineVariant.TRANSLUCENT, phase));
            var bindings = new HashMap<String, UniformType>();
            for (var group : pipeline.getBindGroupLayouts())
                for (var uniform : group.uniforms()) bindings.put(uniform.name(), uniform.type());

            for (var stage : pipeline.getShaders().entrySet()) {
                ShaderType type = stage.getKey();
                String path = shaderPath(stage.getValue().toString(), type == ShaderType.VERTEX ? ".vsh" : ".fsh");
                for (boolean explicitDepth : type == ShaderType.FRAGMENT ? List.of(false, true) : List.of(false)) {
                    String label = phase + " " + type + (explicitDepth ? " (explicit depth)" : "");
                    try (var module = compile(compiler, path, type, pipeline.getShaderDefines(), explicitDepth)) {
                        for (var descriptor : module.reflect().descriptors()) {
                            var binding = bindings.get(descriptor.name());
                            if (binding == null || (descriptor.resourceType() == SPVC_RESOURCE_TYPE_SUBPASS_INPUT && binding != UniformType.INPUT_ATTACHMENT))
                                fail(label + " unbound descriptor " + descriptor.name());
                        }
                        System.out.println("COMPILED particle " + label);
                    } catch (Exception e) {
                        fail(label + ": " + e.getMessage());
                    }
                }
            }
        }
        System.out.println("SUMMARY shaders=" + shaderPaths.size() + " compiled=" + compiled + " effects=" + configs.size() + " failures=" + failures);
        System.exit(failures == 0 ? 0 : 1);
    }
}
