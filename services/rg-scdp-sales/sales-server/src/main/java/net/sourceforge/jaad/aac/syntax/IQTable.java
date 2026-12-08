package net.sourceforge.jaad.aac.syntax;

/**
 * JCodec 0.2.5's AAC decoder indexes this table by the absolute spectral
 * coefficient. Its bundled table omits the final legal escape magnitude, 8191.
 * Keep the decoder's package and field contract so both ADTS and M4A use the
 * complete table. Revisit this override when updating JCodec.
 */
interface IQTable {
    float[] IQ_TABLE = inverseQuantizationTable();

    private static float[] inverseQuantizationTable() {
        float[] values = new float[8192];
        for (int magnitude = 0; magnitude < values.length; magnitude++) {
            values[magnitude] = (float) StrictMath.pow(magnitude, 4.0 / 3.0);
        }
        return values;
    }
}
