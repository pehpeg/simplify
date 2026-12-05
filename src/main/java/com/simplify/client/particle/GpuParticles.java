package com.simplify.client.particle;

import com.simplify.Simplify;
import com.simplify.SimplifyConfig;
import com.simplify.client.Stats;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;

/**
 * GPU-driven billboard particles (OpenGL 4.3).
 * <p>
 * Normally every particle builds 4 vertices on the CPU (allocating 4+ Vec3d objects, doing the billboard
 * rotation math in Java and pushing 112 bytes through BufferBuilder). Here, standard particles instead write
 * one 48-byte record into a staging buffer, which is uploaded to an SSBO. A compute shader then:
 * <ul>
 *   <li>rebuilds the exact vanilla billboard (including the quaternion roll used by spell/rotating particles),</li>
 *   <li>drops particles that would cover less than {@code minParticlePixels} on screen,</li>
 *   <li>writes triangles straight into a second SSBO that is then bound as a vertex buffer.</li>
 * </ul>
 * The result is drawn with the fixed-function pipeline in vanilla's own vertex layout, so fog, the lightmap,
 * alpha test and blending all behave exactly as before and nothing depends on a custom fragment shader.
 * Output slots are fixed per particle (culled ones become degenerate triangles) so draw order stays identical
 * to vanilla and translucent particles don't shimmer.
 * <p>
 * Only particles that reach the base {@code Particle.renderParticle} are captured. Particles with fully custom
 * rendering (block-break debris, item pickup, modded effects) silently stay on the normal path.
 */
public final class GpuParticles {
    /** Vanilla caps each layer queue at 16384, and we flush once per queue. */
    private static final int CAPACITY = 16384;
    private static final int IN_STRIDE = 48;           // vec4 posScale, vec4 uv, uvec4 (color, light, angle, pad)
    private static final int VERTEX_STRIDE = 28;       // matches PARTICLE_POSITION_TEX_COLOR_LMAP
    private static final int VERTS_PER_PARTICLE = 6;   // two triangles
    private static final int LOCAL_SIZE = 64;

    private static final String COMPUTE_SRC = String.join("\n",
            "#version 430",
            "layout(local_size_x = " + LOCAL_SIZE + ") in;",
            "struct ParticleIn { vec4 posScale; vec4 uv; uvec4 misc; };",
            "layout(std430, binding = 0) readonly buffer InBuf { ParticleIn particles[]; };",
            "layout(std430, binding = 1) writeonly buffer OutBuf { uint verts[]; };",
            "uniform int uCount;",
            "uniform vec4 uRotA;",      // rotationX, rotationZ, rotationYZ, rotationXY (as passed to renderParticle)
            "uniform float uRotB;",     // rotationXZ
            "uniform vec3 uViewDir;",   // Particle.cameraViewDir
            "uniform float uPixelScale;",
            "uniform float uMinPixels;",
            "",
            "vec3 roll(vec3 v, vec3 q, float w) {",
            "    return q * (2.0 * dot(v, q)) + v * (w * w - dot(q, q)) + cross(q, v) * (2.0 * w);",
            "}",
            "void emit(uint slot, vec3 p, float u, float v, uint col, uint light) {",
            "    uint o = slot * 7u;",
            "    verts[o]      = floatBitsToUint(p.x);",
            "    verts[o + 1u] = floatBitsToUint(p.y);",
            "    verts[o + 2u] = floatBitsToUint(p.z);",
            "    verts[o + 3u] = floatBitsToUint(u);",
            "    verts[o + 4u] = floatBitsToUint(v);",
            "    verts[o + 5u] = col;",
            "    verts[o + 6u] = light;",
            "}",
            "void main() {",
            "    uint id = gl_GlobalInvocationID.x;",
            "    if (id >= uint(uCount)) return;",
            "    ParticleIn P = particles[id];",
            "    vec3 c = P.posScale.xyz;",
            "    float s = P.posScale.w;",
            "    uint base = id * 6u;",
            "    float dist = length(c);",
            "    if (uMinPixels > 0.0 && dist > 2.0 && (2.0 * s / dist) * uPixelScale < uMinPixels) {",
            "        for (uint k = 0u; k < 6u; k++) emit(base + k, vec3(0.0), 0.0, 0.0, 0u, 0u);",
            "        return;",
            "    }",
            "    float rX = uRotA.x, rZ = uRotA.y, rYZ = uRotA.z, rXY = uRotA.w, rXZ = uRotB;",
            "    vec3 o0 = vec3(-rX * s - rXY * s, -rZ * s, -rYZ * s - rXZ * s);",
            "    vec3 o1 = vec3(-rX * s + rXY * s,  rZ * s, -rYZ * s + rXZ * s);",
            "    vec3 o2 = vec3( rX * s + rXY * s,  rZ * s,  rYZ * s + rXZ * s);",
            "    vec3 o3 = vec3( rX * s - rXY * s, -rZ * s,  rYZ * s - rXZ * s);",
            "    float angle = uintBitsToFloat(P.misc.z);",
            "    if (angle != 0.0) {",
            "        float w = cos(angle * 0.5);",
            "        vec3 q = sin(angle * 0.5) * uViewDir;",
            "        o0 = roll(o0, q, w); o1 = roll(o1, q, w); o2 = roll(o2, q, w); o3 = roll(o3, q, w);",
            "    }",
            "    float u0 = P.uv.x, u1 = P.uv.y, v0 = P.uv.z, v1 = P.uv.w;",
            "    uint col = P.misc.x, light = P.misc.y;",
            // vanilla corner order: 0:(u1,v1) 1:(u1,v0) 2:(u0,v0) 3:(u0,v1); quad -> triangles (0,1,2) (0,2,3)
            "    emit(base,      c + o0, u1, v1, col, light);",
            "    emit(base + 1u, c + o1, u1, v0, col, light);",
            "    emit(base + 2u, c + o2, u0, v0, col, light);",
            "    emit(base + 3u, c + o0, u1, v1, col, light);",
            "    emit(base + 4u, c + o2, u0, v0, col, light);",
            "    emit(base + 5u, c + o3, u0, v1, col, light);",
            "}");

    private enum State { UNINITIALIZED, READY, UNSUPPORTED, FAILED }

    private static State state = State.UNINITIALIZED;
    private static String failReason = "";

    private static int program;
    private static int inBuffer;
    private static final int[] outBuffers = new int[2];
    private static int outIndex;
    private static int locCount, locRotA, locRotB, locViewDir, locPixelScale, locMinPixels;

    private static ByteBuffer staging;
    private static int count;
    private static boolean capturing;
    private static BufferBuilder target;
    private static float rotX, rotZ, rotYZ, rotXY, rotXZ;

    // ------------------------------------------------------------------ public API (render thread only)

    public static String statusString() {
        if (!SimplifyConfig.GPU.computeParticles) {
            return "off";
        }
        switch (state) {
            case READY:
                return "on";
            case UNSUPPORTED:
                return "unsupported (needs GL 4.3)";
            case FAILED:
                return "failed: " + failReason;
            default:
                return "pending";
        }
    }

    /** Called right after ParticleManager begins a layer's BufferBuilder. */
    public static void beginBatch(BufferBuilder buffer) {
        if (capturing) {
            endBatch(); // safety: never lose a pending batch
        }
        if (!SimplifyConfig.enabled || !SimplifyConfig.GPU.computeParticles) {
            return;
        }
        // The GPU path has a fixed cost per batch (upload, dispatch, barrier): only worth it with many particles.
        if (com.simplify.client.Stats.sPartChecked < SimplifyConfig.GPU.minGpuParticles) {
            return;
        }
        if (state == State.UNINITIALIZED) {
            init();
        }
        if (state != State.READY || buffer.getVertexFormat() != DefaultVertexFormats.PARTICLE_POSITION_TEX_COLOR_LMAP) {
            return;
        }
        capturing = true;
        target = buffer;
        count = 0;
        staging.clear();
    }

    public static boolean isCapturing(BufferBuilder buffer) {
        return capturing && buffer == target && count < CAPACITY;
    }

    /** Records one particle. Values are exactly what vanilla's Particle.renderParticle would have used. */
    public static void add(float rx, float rz, float ryz, float rxy, float rxz,
                           float x, float y, float z, float halfSize,
                           float u0, float u1, float v0, float v1,
                           float r, float g, float b, float a,
                           int packedLight, float angle) {
        if (count == 0) {
            rotX = rx;
            rotZ = rz;
            rotYZ = ryz;
            rotXY = rxy;
            rotXZ = rxz;
        }
        ByteBuffer s = staging;
        s.putFloat(x).putFloat(y).putFloat(z).putFloat(halfSize);
        s.putFloat(u0).putFloat(u1).putFloat(v0).putFloat(v1);
        s.putInt(packColor(r, g, b, a));
        s.putInt(packedLight); // shorts (block, sky) in little-endian == the brightness int itself
        s.putFloat(angle);
        s.putInt(0);
        count++;
    }

    /** Called right after ParticleManager draws the layer's CPU-built vertices. */
    public static void endBatch() {
        if (!capturing) {
            return;
        }
        capturing = false;
        target = null;
        int n = count;
        count = 0;
        if (n == 0) {
            return;
        }
        try {
            dispatchAndDraw(n);
            Stats.partGpu += n;
        } catch (Throwable t) {
            fail("draw error: " + t.getMessage(), t);
        }
    }

    // ------------------------------------------------------------------ internals

    private static void dispatchAndDraw(int n) {
        int prevProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevArrayBuffer = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);

        int out = outBuffers[outIndex];
        outIndex ^= 1;

        // Upload particle records (orphan + sub-data keeps the driver from stalling on last frame's buffer).
        staging.flip();
        GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, inBuffer);
        GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER, (long) CAPACITY * IN_STRIDE, GL15.GL_STREAM_DRAW);
        GL15.glBufferSubData(GL43.GL_SHADER_STORAGE_BUFFER, 0L, staging);
        GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, 0);

        // Compute: expand + cull.
        Minecraft mc = Minecraft.getMinecraft();
        float fovRad = (float) Math.toRadians(Math.max(10.0f, mc.gameSettings.fovSetting));
        float pixelScale = mc.displayHeight / (2.0f * (float) Math.tan(fovRad * 0.5f));

        GL20.glUseProgram(program);
        GL20.glUniform1i(locCount, n);
        GL20.glUniform4f(locRotA, rotX, rotZ, rotYZ, rotXY);
        GL20.glUniform1f(locRotB, rotXZ);
        net.minecraft.util.math.Vec3d vd = net.minecraft.client.particle.Particle.cameraViewDir;
        GL20.glUniform3f(locViewDir, vd == null ? 0f : (float) vd.x, vd == null ? 0f : (float) vd.y, vd == null ? 0f : (float) vd.z);
        GL20.glUniform1f(locPixelScale, pixelScale);
        GL20.glUniform1f(locMinPixels, (float) SimplifyConfig.GPU.minParticlePixels);
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, inBuffer);
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, out);
        GL43.glDispatchCompute((n + LOCAL_SIZE - 1) / LOCAL_SIZE, 1, 1);
        GL42.glMemoryBarrier(GL42.GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT);
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 0, 0);
        GL30.glBindBufferBase(GL43.GL_SHADER_STORAGE_BUFFER, 1, 0);
        GL20.glUseProgram(prevProgram);

        // Draw the generated vertices with the fixed-function pipeline, in vanilla's particle layout.
        if (prevVao != 0) {
            GL30.glBindVertexArray(0);
        }
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, out);

        GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, 0L);
        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, 12L);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);

        GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE, 20L);
        GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
        GL11.glTexCoordPointer(2, GL11.GL_SHORT, VERTEX_STRIDE, 24L);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);

        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, n * VERTS_PER_PARTICLE);

        GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
        GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
        GlStateManager.resetColor();
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
        GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);

        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevArrayBuffer);
        if (prevVao != 0) {
            GL30.glBindVertexArray(prevVao);
        }
    }

    private static void init() {
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (!caps.OpenGL43) {
                state = State.UNSUPPORTED;
                Simplify.LOG.info("GPU particles disabled: OpenGL 4.3 (compute shaders + SSBOs) not available.");
                return;
            }

            int shader = GL20.glCreateShader(GL43.GL_COMPUTE_SHADER);
            GL20.glShaderSource(shader, COMPUTE_SRC);
            GL20.glCompileShader(shader);
            if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
                String log = GL20.glGetShaderInfoLog(shader, 4096);
                GL20.glDeleteShader(shader);
                fail("compile error", new RuntimeException(log));
                return;
            }
            program = GL20.glCreateProgram();
            GL20.glAttachShader(program, shader);
            GL20.glLinkProgram(program);
            GL20.glDetachShader(program, shader);
            GL20.glDeleteShader(shader);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                fail("link error", new RuntimeException(GL20.glGetProgramInfoLog(program, 4096)));
                return;
            }
            locCount = GL20.glGetUniformLocation(program, "uCount");
            locRotA = GL20.glGetUniformLocation(program, "uRotA");
            locRotB = GL20.glGetUniformLocation(program, "uRotB");
            locViewDir = GL20.glGetUniformLocation(program, "uViewDir");
            locPixelScale = GL20.glGetUniformLocation(program, "uPixelScale");
            locMinPixels = GL20.glGetUniformLocation(program, "uMinPixels");

            inBuffer = GL15.glGenBuffers();
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, inBuffer);
            GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER, (long) CAPACITY * IN_STRIDE, GL15.GL_STREAM_DRAW);
            for (int i = 0; i < outBuffers.length; i++) {
                outBuffers[i] = GL15.glGenBuffers();
                GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, outBuffers[i]);
                GL15.glBufferData(GL43.GL_SHADER_STORAGE_BUFFER,
                        (long) CAPACITY * VERTS_PER_PARTICLE * VERTEX_STRIDE, GL15.GL_DYNAMIC_COPY);
            }
            GL15.glBindBuffer(GL43.GL_SHADER_STORAGE_BUFFER, 0);

            staging = BufferUtils.createByteBuffer(CAPACITY * IN_STRIDE); // native byte order
            state = State.READY;
            Simplify.LOG.info("GPU particles ready (compute shader + SSBO path).");
        } catch (Throwable t) {
            fail("init error: " + t.getMessage(), t);
        }
    }

    private static void fail(String reason, Throwable t) {
        state = State.FAILED;
        failReason = reason;
        capturing = false;
        target = null;
        Simplify.LOG.error("GPU particles disabled ({}). Falling back to the normal particle path.", reason, t);
    }

    private static int packColor(float r, float g, float b, float a) {
        int ri = clamp255(r), gi = clamp255(g), bi = clamp255(b), ai = clamp255(a);
        return ri | (gi << 8) | (bi << 16) | (ai << 24); // RGBA bytes in memory (little-endian)
    }

    private static int clamp255(float f) {
        int i = (int) (f * 255.0f);
        return i < 0 ? 0 : (i > 255 ? 255 : i);
    }

    private GpuParticles() {
    }
}
