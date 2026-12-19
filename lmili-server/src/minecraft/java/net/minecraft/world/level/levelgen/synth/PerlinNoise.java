package net.minecraft.world.level.levelgen.synth;

import com.google.common.annotations.VisibleForTesting;
import net.minecraft.util.Interval;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
// Paper start - optimise chunk generation
import ca.spottedleaf.moonrise.patches.chunk_gen.noise.NoiseGradients;
import static ca.spottedleaf.moonrise.patches.chunk_gen.noise.NoiseGradients.DEBUG_NOISE;
import static ca.spottedleaf.moonrise.patches.chunk_gen.noise.NoiseGradients.USE_FMA;
import static ca.spottedleaf.moonrise.patches.chunk_gen.noise.NoiseGradients.PERM_MASK;
import static ca.spottedleaf.moonrise.patches.chunk_gen.noise.NoiseGradients.PERM_SIZE;
import static ca.spottedleaf.moonrise.patches.chunk_gen.noise.NoiseGradients.PERM_SHIFT;
// Paper end - optimise chunk generation

public class PerlinNoise extends GradientNoise implements ca.spottedleaf.moonrise.patches.chunk_gen.noise.ChunkGenPerlinNoise { // Paper - optimise chunk generation
    public static final Interval RANGE = Interval.ofSymmetric(2.0F);
    public static final double STANDARD_DEVIATION = 0.2702247831245211;

    // Paper start - optimise chunk generation
    protected final char[] pAdj = new char[PERM_SIZE];

    @Override
    public final char[] moonrise$getPAdj() {
        return this.pAdj;
    }

    private final int p(final int x) {
        return this.perms[x & PERM_MASK] & PERM_MASK;
    }
    // Paper end - optimise chunk generation

    public PerlinNoise(final RandomSource random) {
        super(random);
        // Paper start - optimise chunk generation
        // Initialise dual p lookup table
        for (int i = 0; i < PERM_SIZE; ++i) {
            this.pAdj[i] = (char)(this.p(i) | (this.p(i + 1) << PERM_SHIFT));
        }
        // Paper end - optimise chunk generation
    }

    @Override
    public Interval range() {
        return RANGE;
    }

    @Override
    public float get(final double x, final double y) {
        return this.get(wrap(x), 0.0, wrap(y));
    }

    @Override
    public float get(final double _x, final double _y, final double _z) {
        double x = wrap(_x) + this.offsetX;
        double y = wrap(_y) + this.offsetY;
        double z = wrap(_z) + this.offsetZ;
        int floorX = Mth.floor(x);
        int floorY = Mth.floor(y);
        int floorZ = Mth.floor(z);
        float relativeX = (float)(x - floorX);
        float relativeY = (float)(y - floorY);
        float relativeZ = (float)(z - floorZ);
        return this.sampleAndLerp(floorX, floorY, floorZ, relativeX, relativeY, relativeZ, relativeY);
    }

    public float noiseWithDerivative(final double _x, final double _y, final double _z, final float[] derivativeOut) {
        double x = wrap(_x) + this.offsetX;
        double y = wrap(_y) + this.offsetY;
        double z = wrap(_z) + this.offsetZ;
        int floorX = Mth.floor(x);
        int floorY = Mth.floor(y);
        int floorZ = Mth.floor(z);
        float relativeX = (float)(x - floorX);
        float relativeY = (float)(y - floorY);
        float relativeZ = (float)(z - floorZ);
        return this.sampleWithDerivative(floorX, floorY, floorZ, relativeX, relativeY, relativeZ, derivativeOut);
    }

    // Paper start - optimise chunk generation
    // Optimise this function (reduce p-table lookups by 2x)
    protected float sampleAndLerp(final int x, final int y, final int z,
                                  final float relativeX, final float relativeY, final float relativeZ,
                                  final float originalRelativeY) {
        final char[] p = this.pAdj;

        // note: since the p table is arithmetic mod PERM_SIZE, we do not need to mask out the upper
        final int x0 = (int)p[x & PERM_MASK];
        final int x1 = x0 >>> PERM_SHIFT;

        final int xy00 = (int)p[(x0 + y) & PERM_MASK];
        final int xy01 = xy00 >>> PERM_SHIFT;

        final int z000 = (int)p[(xy00 + z) & PERM_MASK];
        final int z001 = (int)p[(xy01 + z) & PERM_MASK];

        final float d000 = NoiseGradients.dot(z000 & 15, relativeX, relativeY, relativeZ);
        final float d001 = NoiseGradients.dot((z000 >>> PERM_SHIFT) & 15, relativeX, relativeY, relativeZ - 1.0F);

        final float d010 = NoiseGradients.dot(z001 & 15, relativeX, relativeY - 1.0F, relativeZ);
        final float d011 = NoiseGradients.dot((z001 >>> PERM_SHIFT) & 15, relativeX, relativeY - 1.0F, relativeZ - 1.0F);


        final int xy10 = (int)p[(x1 + y) & PERM_MASK];
        final int xy11 = xy10 >>> PERM_SHIFT;

        final int z100 = (int)p[(xy10 + z) & PERM_MASK];
        final int z101 = (int)p[(xy11 + z) & PERM_MASK];

        final float d100 = NoiseGradients.dot(z100 & 15, relativeX - 1.0F, relativeY, relativeZ);
        final float d101 = NoiseGradients.dot((z100 >>> PERM_SHIFT) & 15, relativeX - 1.0F, relativeY, relativeZ - 1.0F);

        final float d110 = NoiseGradients.dot(z101 & 15, relativeX - 1.0F, relativeY - 1.0F, relativeZ);
        final float d111 = NoiseGradients.dot((z101 >>> PERM_SHIFT) & 15, relativeX - 1.0F, relativeY - 1.0F, relativeZ - 1.0F);

        final float ret = Mth.lerp3(Mth.smoothstep(relativeX), Mth.smoothstep(originalRelativeY), Mth.smoothstep(relativeZ), d000, d100, d010, d110, d001, d101, d011, d111);
        if (!DEBUG_NOISE) {
            return ret;
        }
        if (ret != this.sampleAndLerpVanilla(x, y, z, relativeX, relativeY, relativeZ, originalRelativeY)) {
            this.sampleAndLerpVanilla(x, y, z, relativeX, relativeY, relativeZ, originalRelativeY);
            throw new IllegalStateException();
        }
        return ret;
    }
    // Paper end - optimise chunk generation

    private float sampleAndLerpVanilla( // Paper - optimise chunk generation - rename, keep for debug parity check
        final int x, final int y, final int z, final float relativeX, final float relativeY, final float relativeZ, final float originalRelativeY
    ) {
        int x0 = this.permute(x);
        int x1 = this.permute(x + 1);
        int xy00 = this.permute(x0 + y);
        int xy01 = this.permute(x0 + y + 1);
        int xy10 = this.permute(x1 + y);
        int xy11 = this.permute(x1 + y + 1);
        float d000 = gradDot(this.permute(xy00 + z), relativeX, relativeY, relativeZ);
        float d100 = gradDot(this.permute(xy10 + z), relativeX - 1.0F, relativeY, relativeZ);
        float d010 = gradDot(this.permute(xy01 + z), relativeX, relativeY - 1.0F, relativeZ);
        float d110 = gradDot(this.permute(xy11 + z), relativeX - 1.0F, relativeY - 1.0F, relativeZ);
        float d001 = gradDot(this.permute(xy00 + z + 1), relativeX, relativeY, relativeZ - 1.0F);
        float d101 = gradDot(this.permute(xy10 + z + 1), relativeX - 1.0F, relativeY, relativeZ - 1.0F);
        float d011 = gradDot(this.permute(xy01 + z + 1), relativeX, relativeY - 1.0F, relativeZ - 1.0F);
        float d111 = gradDot(this.permute(xy11 + z + 1), relativeX - 1.0F, relativeY - 1.0F, relativeZ - 1.0F);
        float xAlpha = Mth.smoothstep(relativeX);
        float yAlpha = Mth.smoothstep(originalRelativeY);
        float zAlpha = Mth.smoothstep(relativeZ);
        return Mth.lerp3(xAlpha, yAlpha, zAlpha, d000, d100, d010, d110, d001, d101, d011, d111);
    }

    // Paper start - optimise chunk generation
    // Optimise this function (reduce p-table lookups by 2x, eliminate redundant coordinate calculation)
    @Override
    public void addToVolume(final DensityBuffer buffer, final DensityVolume volume,
                            final double xzScale, final double yScale, final float amplitude) {
        final float[] vanillaNoise;
        if (DEBUG_NOISE) {
            final float[] cpy = buffer.values.clone();
            this.addToVolumeVanilla(buffer, volume, xzScale, yScale, amplitude);
            vanillaNoise = buffer.values.clone();
            System.arraycopy(cpy, 0, buffer.values, 0, cpy.length);
        }
        float d000xz = 0.0F;
        float d100xz = 0.0F;
        float d010xz = 0.0F;
        float d110xz = 0.0F;
        float d001xz = 0.0F;
        float d101xz = 0.0F;
        float d011xz = 0.0F;
        float d111xz = 0.0F;
        float g000y = 0.0F;
        float g100y = 0.0F;
        float g010y = 0.0F;
        float g110y = 0.0F;
        float g001y = 0.0F;
        float g101y = 0.0F;
        float g011y = 0.0F;
        float g111y = 0.0F;

        final int sX = volume.sizeX();
        final int sY = volume.sizeY();
        final int sZ = volume.sizeZ();

        final NoiseGradients.CoordCache[] cacheX = NoiseGradients.getCoordCache(NoiseGradients.COORD_CACHE_X, sX);
        final NoiseGradients.CoordCache[] cacheY = NoiseGradients.getCoordCache(NoiseGradients.COORD_CACHE_Y, sY);
        final NoiseGradients.CoordCache[] cacheZ = NoiseGradients.getCoordCache(NoiseGradients.COORD_CACHE_Z, sZ);

        // only compute coordinate ONCE
        // note: we do not need the floating point value of the coordinate, all we need is floor, alpha, and relative

        double xv = (double)volume.minBlockX(), xi = (double)volume.stepBlockX();
        for (int x = 0; x < sX; ++x, xv += xi) {
            final double val = wrap(xv * xzScale) + this.offsetX;
            final double floorD = Math.floor(val);
            final int floor = (int)(long)floorD;
            final float relative = (float)(val - floorD);
            final float alpha = Mth.smoothstep(relative);

            final NoiseGradients.CoordCache cx = cacheX[x];

            cx.floor = floor;
            cx.alpha = alpha;
            cx.relative = relative;
        }
        double yv = (double)volume.minBlockY(), yi = (double)volume.stepBlockY();
        for (int y = 0; y < sY; ++y, yv += yi) {
            final double val = wrap(yv * yScale) + this.offsetY;
            final double floorD = Math.floor(val);
            final int floor = (int)(long)floorD;
            final float relative = (float)(val - floorD);
            final float alpha = Mth.smoothstep(relative);

            final NoiseGradients.CoordCache cy = cacheY[y];

            cy.floor = floor;
            cy.alpha = alpha;
            cy.relative = relative;
        }
        double zv = (double)volume.minBlockZ(), zi = (double)volume.stepBlockZ();
        for (int z = 0; z < sZ; ++z, zv += zi) {
            final double val = wrap(zv * xzScale) + this.offsetZ;
            final double floorD = Math.floor(val);
            final int floor = (int)(long)floorD;
            final float relative = (float)(val - floorD);
            final float alpha = Mth.smoothstep(relative);

            final NoiseGradients.CoordCache cz = cacheZ[z];

            cz.floor = floor;
            cz.alpha = alpha;
            cz.relative = relative;
        }

        // index = indexY + indexX*(sizeY) + indexZ*(sizeY*sizeX)

        final char[] p = this.pAdj;

        // re-order X to be primary so we never repeat the p table lookup
        // note: this means we can no longer store index
        for (int indexX = 0; indexX < sX; ++indexX) {
            final NoiseGradients.CoordCache cx = cacheX[indexX];
            final int floorX = cx.floor;
            final float alphaX = cx.alpha;
            final float relativeX = cx.relative;
            // note: since the p table is arithmetic mod PERM_SIZE, we do not need to mask out the upper
            final int x0 = (int)p[floorX & PERM_MASK];
            final int x1 = x0 >>> PERM_SHIFT;

            for (int indexZ = 0; indexZ < sZ; ++indexZ) {
                final NoiseGradients.CoordCache cz = cacheZ[indexZ];
                final int floorZ = cz.floor;
                final float alphaZ = cz.alpha;
                final float relativeZ = cz.relative;
                int lastFloorY = Integer.MIN_VALUE;

                int index = sY*(indexX + indexZ*sX);
                for (int indexY = 0; indexY < sY; ++indexY) {
                    final NoiseGradients.CoordCache cy = cacheY[indexY];
                    final int floorY = cy.floor;
                    final float alphaY = cy.alpha;
                    final float relativeY = cy.relative;
                    if (lastFloorY != floorY) {
                        lastFloorY = floorY;
                        final int xy00 = (int)p[(x0 + floorY) & PERM_MASK];
                        final int xy01 = xy00 >>> PERM_SHIFT;

                        final int z000 = (int)p[(xy00 + floorZ) & PERM_MASK];
                        final int z010 = (int)p[(xy01 + floorZ) & PERM_MASK];
                        final int g000 = z000 & 15;
                        final int g001 = (z000 >>> PERM_SHIFT) & 15;
                        d000xz = NoiseGradients.dotXz(g000, relativeX, relativeZ);
                        g000y = NoiseGradients.gradY(g000);
                        d001xz = NoiseGradients.dotXz(g001, relativeX, relativeZ - 1.0F);
                        g001y = NoiseGradients.gradY(g001);

                        final int g010 = z010 & 15;
                        final int g011 = (z010 >>> PERM_SHIFT) & 15;
                        d010xz = NoiseGradients.dotXz(g010, relativeX, relativeZ);
                        g010y = NoiseGradients.gradY(g010);
                        d011xz = NoiseGradients.dotXz(g011, relativeX, relativeZ - 1.0F);
                        g011y = NoiseGradients.gradY(g011);

                        final int xy10 = (int)p[(x1 + floorY) & PERM_MASK];
                        final int xy11 = xy10 >>> PERM_SHIFT;

                        final int z100 = (int)p[(xy10 + floorZ) & PERM_MASK];
                        final int z110 = (int)p[(xy11 + floorZ) & PERM_MASK];
                        final int g100 = z100 & 15;
                        final int g101 = (z100 >>> PERM_SHIFT) & 15;
                        d100xz = NoiseGradients.dotXz(g100, relativeX - 1.0F, relativeZ);
                        g100y = NoiseGradients.gradY(g100);
                        d101xz = NoiseGradients.dotXz(g101, relativeX - 1.0F, relativeZ - 1.0F);
                        g101y = NoiseGradients.gradY(g101);

                        final int g110 = z110 & 15;
                        final int g111 = (z110 >>> PERM_SHIFT) & 15;
                        d110xz = NoiseGradients.dotXz(g110, relativeX - 1.0F, relativeZ);
                        g110y = NoiseGradients.gradY(g110);
                        d111xz = NoiseGradients.dotXz(g111, relativeX - 1.0F, relativeZ - 1.0F);
                        g111y = NoiseGradients.gradY(g111);
                    }

                    if (USE_FMA) {
                        buffer.values[index++] += amplitude * Mth.lerp3(
                            alphaX, alphaY, alphaZ,
                            Math.fma(g000y, relativeY, d000xz), Math.fma(g100y, relativeY, d100xz), Math.fma(g010y, (relativeY - 1.0F), d010xz),
                            Math.fma(g110y, (relativeY - 1.0F), d110xz), Math.fma(g001y, relativeY, d001xz), Math.fma(g101y, relativeY, d101xz),
                            Math.fma(g011y, (relativeY - 1.0F), d011xz), Math.fma(g111y, (relativeY - 1.0F), d111xz)
                        );
                    } else {
                        buffer.values[index++] += amplitude * Mth.lerp3(
                            alphaX, alphaY, alphaZ,
                            d000xz + g000y * relativeY, d100xz + g100y * relativeY, d010xz + g010y * (relativeY - 1.0F),
                            d110xz + g110y * (relativeY - 1.0F), d001xz + g001y * relativeY, d101xz + g101y * relativeY,
                            d011xz + g011y * (relativeY - 1.0F), d111xz + g111y * (relativeY - 1.0F)
                        );
                    }
                }
            }
        }

        if (DEBUG_NOISE) {
            if (!java.util.Arrays.equals(vanillaNoise, buffer.values)) {
                throw new IllegalStateException();
            }
        }
    }
    // Paper end - optimise chunk generation

    private void addToVolumeVanilla(final DensityBuffer buffer, final DensityVolume volume, final double xzScale, final double yScale, final float amplitude) { // Paper - optimise chunk generation - rename, keep for debug parity check
        float d000xz = 0.0F;
        float d100xz = 0.0F;
        float d010xz = 0.0F;
        float d110xz = 0.0F;
        float d001xz = 0.0F;
        float d101xz = 0.0F;
        float d011xz = 0.0F;
        float d111xz = 0.0F;
        float g000y = 0.0F;
        float g100y = 0.0F;
        float g010y = 0.0F;
        float g110y = 0.0F;
        float g001y = 0.0F;
        float g101y = 0.0F;
        float g011y = 0.0F;
        float g111y = 0.0F;
        int index = 0;

        for (int indexZ = 0; indexZ < volume.sizeZ(); indexZ++) {
            double z = wrap(volume.blockZ(indexZ) * xzScale) + this.offsetZ;
            int floorZ = Mth.floor(z);
            float relativeZ = (float)(z - floorZ);
            float alphaZ = Mth.smoothstep(relativeZ);

            for (int indexX = 0; indexX < volume.sizeX(); indexX++) {
                double x = wrap(volume.blockX(indexX) * xzScale) + this.offsetX;
                int floorX = Mth.floor(x);
                float relativeX = (float)(x - floorX);
                int x0 = this.permute(floorX);
                int x1 = this.permute(floorX + 1);
                float alphaX = Mth.smoothstep(relativeX);
                int lastFloorY = Integer.MIN_VALUE;

                for (int indexY = 0; indexY < volume.sizeY(); indexY++) {
                    double y = wrap(volume.blockY(indexY) * yScale) + this.offsetY;
                    int floorY = Mth.floor(y);
                    float relativeY = (float)(y - floorY);
                    float alphaY = Mth.smoothstep(relativeY);
                    if (lastFloorY != floorY) {
                        int xy00 = this.permute(x0 + floorY);
                        int xy01 = this.permute(x0 + floorY + 1);
                        int xy10 = this.permute(x1 + floorY);
                        int xy11 = this.permute(x1 + floorY + 1);
                        GradientNoise.Gradient g000 = this.permuteToGrad(xy00 + floorZ);
                        d000xz = g000.dotXz(relativeX, relativeZ);
                        g000y = g000.y();
                        GradientNoise.Gradient g100 = this.permuteToGrad(xy10 + floorZ);
                        d100xz = g100.dotXz(relativeX - 1.0F, relativeZ);
                        g100y = g100.y();
                        GradientNoise.Gradient g010 = this.permuteToGrad(xy01 + floorZ);
                        d010xz = g010.dotXz(relativeX, relativeZ);
                        g010y = g010.y();
                        GradientNoise.Gradient g110 = this.permuteToGrad(xy11 + floorZ);
                        d110xz = g110.dotXz(relativeX - 1.0F, relativeZ);
                        g110y = g110.y();
                        GradientNoise.Gradient g001 = this.permuteToGrad(xy00 + floorZ + 1);
                        d001xz = g001.dotXz(relativeX, relativeZ - 1.0F);
                        g001y = g001.y();
                        GradientNoise.Gradient g101 = this.permuteToGrad(xy10 + floorZ + 1);
                        d101xz = g101.dotXz(relativeX - 1.0F, relativeZ - 1.0F);
                        g101y = g101.y();
                        GradientNoise.Gradient g011 = this.permuteToGrad(xy01 + floorZ + 1);
                        d011xz = g011.dotXz(relativeX, relativeZ - 1.0F);
                        g011y = g011.y();
                        GradientNoise.Gradient g111 = this.permuteToGrad(xy11 + floorZ + 1);
                        d111xz = g111.dotXz(relativeX - 1.0F, relativeZ - 1.0F);
                        g111y = g111.y();
                        lastFloorY = floorY;
                    }

                    buffer.addTo(
                        index,
                        amplitude
                            * Mth.lerp3(
                                alphaX,
                                alphaY,
                                alphaZ,
                                d000xz + g000y * relativeY,
                                d100xz + g100y * relativeY,
                                d010xz + g010y * (relativeY - 1.0F),
                                d110xz + g110y * (relativeY - 1.0F),
                                d001xz + g001y * relativeY,
                                d101xz + g101y * relativeY,
                                d011xz + g011y * (relativeY - 1.0F),
                                d111xz + g111y * (relativeY - 1.0F)
                            )
                    );
                    index++;
                }
            }
        }
    }

    private float sampleWithDerivative(final int x, final int y, final int z, final float xr, final float yr, final float zr, final float[] derivativeOut) {
        int x0 = this.permute(x);
        int x1 = this.permute(x + 1);
        int xy00 = this.permute(x0 + y);
        int xy01 = this.permute(x0 + y + 1);
        int xy10 = this.permute(x1 + y);
        int xy11 = this.permute(x1 + y + 1);
        GradientNoise.Gradient g000 = this.permuteToGrad(xy00 + z);
        GradientNoise.Gradient g100 = this.permuteToGrad(xy10 + z);
        GradientNoise.Gradient g010 = this.permuteToGrad(xy01 + z);
        GradientNoise.Gradient g110 = this.permuteToGrad(xy11 + z);
        GradientNoise.Gradient g001 = this.permuteToGrad(xy00 + z + 1);
        GradientNoise.Gradient g101 = this.permuteToGrad(xy10 + z + 1);
        GradientNoise.Gradient g011 = this.permuteToGrad(xy01 + z + 1);
        GradientNoise.Gradient g111 = this.permuteToGrad(xy11 + z + 1);
        float d000 = g000.dot(xr, yr, zr);
        float d100 = g100.dot(xr - 1.0F, yr, zr);
        float d010 = g010.dot(xr, yr - 1.0F, zr);
        float d110 = g110.dot(xr - 1.0F, yr - 1.0F, zr);
        float d001 = g001.dot(xr, yr, zr - 1.0F);
        float d101 = g101.dot(xr - 1.0F, yr, zr - 1.0F);
        float d011 = g011.dot(xr, yr - 1.0F, zr - 1.0F);
        float d111 = g111.dot(xr - 1.0F, yr - 1.0F, zr - 1.0F);
        float xAlpha = Mth.smoothstep(xr);
        float yAlpha = Mth.smoothstep(yr);
        float zAlpha = Mth.smoothstep(zr);
        float d1x = Mth.lerp3(xAlpha, yAlpha, zAlpha, g000.x(), g100.x(), g010.x(), g110.x(), g001.x(), g101.x(), g011.x(), g111.x());
        float d1y = Mth.lerp3(xAlpha, yAlpha, zAlpha, g000.y(), g100.y(), g010.y(), g110.y(), g001.y(), g101.y(), g011.y(), g111.y());
        float d1z = Mth.lerp3(xAlpha, yAlpha, zAlpha, g000.z(), g100.z(), g010.z(), g110.z(), g001.z(), g101.z(), g011.z(), g111.z());
        float d2x = Mth.lerp2(yAlpha, zAlpha, d100 - d000, d110 - d010, d101 - d001, d111 - d011);
        float d2y = Mth.lerp2(zAlpha, xAlpha, d010 - d000, d011 - d001, d110 - d100, d111 - d101);
        float d2z = Mth.lerp2(xAlpha, yAlpha, d001 - d000, d101 - d100, d011 - d010, d111 - d110);
        float xSD = Mth.smoothstepDerivative(xr);
        float ySD = Mth.smoothstepDerivative(yr);
        float zSD = Mth.smoothstepDerivative(zr);
        float dX = d1x + xSD * d2x;
        float dY = d1y + ySD * d2y;
        float dZ = d1z + zSD * d2z;
        derivativeOut[0] += dX;
        derivativeOut[1] += dY;
        derivativeOut[2] += dZ;
        return Mth.lerp3(xAlpha, yAlpha, zAlpha, d000, d100, d010, d110, d001, d101, d011, d111);
    }

    @VisibleForTesting
    public void parityConfigString(final StringBuilder sb) {
        NoiseUtils.parityNoiseOctaveConfigString(sb, this.offsetX, this.offsetY, this.offsetZ, this.perms);
    }
}
