package io.github.fromage.qraven.tests;

import io.github.fromage.qraven.hardcoded.Cbor;
import io.github.fromage.qraven.hardcoded.ModuleInfo;
import io.github.fromage.qraven.hardcoded.StateStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the decoder does with a state it can not use, case by case, checked against the reflective decoder it
 * replaced: the same outcome (no state, or the same exception with the same message), so that incremental generation
 * falls back to regeneration exactly as before.
 */
class StateStoreCorruptionTest {

    private static final String VERSION = "1.2.3";
    private static final Path ROOT = Path.of("/projects/demo");
    private static final String KEY = "environment-1";

    /** A state file around the given records (each a byte string), with a valid checksum. */
    private static byte[] file(String schema, int formatVersion, String[] strings, byte[]... records) {
        Cbor.Writer payload = new Cbor.Writer();
        payload.array(8).uint(formatVersion).text(VERSION).text(schema).text(ROOT.toString()).text(KEY);
        payload.array(strings.length);
        for (String s : strings) {
            payload.text(s);
        }
        payload.array(records.length);
        for (int i = 0; i < records.length; i++) {
            payload.text("com.test:m" + i);
        }
        payload.array(records.length);
        for (byte[] record : records) {
            payload.bytes(record);
        }
        byte[] body = payload.toByteArray();
        CRC32 crc = new CRC32();
        crc.update(body);
        return new Cbor.Writer().array(2).bytes(body).uint(crc.getValue()).toByteArray();
    }

    private static String schema() {
        return ReflectiveStateOracle.schemaHash();
    }

    private static int fieldCount() {
        return ModuleInfoFixtures.declaredFields().size();
    }

    // ------------------------------------------------------------ the file is not usable: no state

    @Test
    void aWrongChecksumIsNoState(@TempDir Path dir) throws Exception {
        byte[] good = file(schema(), StateStore.FORMAT_VERSION, new String[0], validRecord());
        good[good.length - 1] ^= 1;
        assertThat(read(dir, good)).isEmpty();
    }

    @Test
    void aSchemaFromAnotherLayoutIsNoState(@TempDir Path dir) throws Exception {
        assertThat(read(dir, file("0123456789abcdef", StateStore.FORMAT_VERSION, new String[0], validRecord()))).isEmpty();
        assertThat(read(dir, file(schema(), StateStore.FORMAT_VERSION, new String[0], validRecord()))).isPresent();
    }

    @Test
    void anotherFormatVersionIsNoState(@TempDir Path dir) throws Exception {
        assertThat(read(dir, file(schema(), StateStore.FORMAT_VERSION + 1, new String[0], validRecord()))).isEmpty();
    }

    /**
     * Format 2 held the reactor dependencies as bare artifactIds, format 3 as groupId:artifactId keys: reading an
     * old state would wire modules to the wrong ones (or to none), so it is no state and generation redoes it all.
     */
    @Test
    void theFormatThatKeyedDependenciesByArtifactIdIsNoState(@TempDir Path dir) throws Exception {
        assertThat(StateStore.FORMAT_VERSION).isGreaterThan(2);
        assertThat(read(dir, file(schema(), 2, new String[0], validRecord()))).isEmpty();
    }

    @Test
    void aTruncatedFileIsNoState(@TempDir Path dir) throws Exception {
        byte[] good = file(schema(), StateStore.FORMAT_VERSION, new String[0], validRecord());
        for (int length : new int[] { 0, 1, 5, good.length / 2, good.length - 1 }) {
            assertThat(read(dir, Arrays.copyOf(good, length))).as("%d of %d bytes", length, good.length).isEmpty();
        }
    }

    @Test
    void aWrittenStateWithTheSchemaOfTheOldCodecIsAccepted(@TempDir Path dir) throws Exception {
        byte[] old = ReflectiveStateOracle.file(VERSION, ROOT, KEY, List.of(ModuleInfoFixtures.populated("a")));
        assertThat(read(dir, old)).isPresent();
    }

    // ------------------------------------------------------------ the checksum is right but a record is not

    @Test
    void aRecordWithTheWrongNumberOfFieldsFailsLikeBefore() throws Exception {
        for (int count : new int[] { 1, fieldCount() - 1, fieldCount() + 1 }) {
            byte[] record = pad(new Cbor.Writer().array(count), count);
            assertSameOutcome(record, new String[0]).contains("has " + count + " fields, expected " + fieldCount());
        }
    }

    @Test
    void aStringReferenceOutsideTheTableFailsLikeBefore() throws Exception {
        // the first field in name order is a list of strings: one reference, to string 5 of an empty table
        byte[] record = pad(new Cbor.Writer().array(fieldCount()).array(1).uint(5), fieldCount());
        assertSameOutcome(record, new String[0]).contains("string reference 5 is outside the table");
    }

    @Test
    void aTruncatedRecordFailsLikeBefore() throws Exception {
        Encoded valid = encoded();
        for (int length : new int[] { fieldCount() + 1, 150, valid.record().length / 2, valid.record().length - 1 }) {
            assertSameOutcome(Arrays.copyOf(valid.record(), length), valid.strings());
        }
    }

    @Test
    void aValueOfTheWrongTypeFailsLikeBefore() throws Exception {
        // a text where the first field, a list, is expected
        assertSameOutcome(pad(new Cbor.Writer().array(fieldCount()).text("nope"), fieldCount()), new String[0])
                .contains("expected CBOR major type 4");
        // a list longer than what is left
        assertSameOutcome(pad(new Cbor.Writer().array(fieldCount()).array(1000), fieldCount()), new String[0])
                .contains("exceeds the remaining data");
        // a boolean field holding null: the same exception class (the old message names the field)
        Cbor.Writer w = new Cbor.Writer().array(fieldCount());
        w.array(0).map(0).array(0).nul();
        assertSameOutcome(pad(w, fieldCount()), new String[0], false);
    }

    @Test
    void anUnreadablePathFailsLikeBefore() throws Exception {
        // baseDir is the 8th field in name order: a path with a NUL character, which Path.of refuses
        Cbor.Writer w = new Cbor.Writer().array(fieldCount());
        w.array(0).map(0).array(0).bool(false).bool(false).nul().uint(0);
        assertSameOutcome(pad(w, fieldCount()), new String[] { "bad\0path" }).contains("Nul");
    }

    @Test
    void anUnreadableModelFailsLikeBefore() throws Exception {
        // flattenedBomModel is stored as XML text: a string that is not XML
        ModuleInfo module = new ModuleInfo();
        module.setFlattenedBomModel(new org.apache.maven.model.Model());
        ReflectiveStateOracle.Strings strings = new ReflectiveStateOracle.Strings();
        byte[] record = ReflectiveStateOracle.encode(module, strings);
        List<String> table = strings.list();
        String[] broken = table.toArray(new String[0]);
        for (int i = 0; i < broken.length; i++) {
            if (broken[i].startsWith("<?xml")) {
                broken[i] = "this is not xml";
            }
        }
        assertSameOutcome(record, broken).contains("invalid stored model");
    }

    @Test
    void unknownFutureFieldsAreRefusedByTheSchemaCheckAndByTheLengthCheck(@TempDir Path dir) throws Exception {
        // a file of a layout with one more field would carry another schema hash: no state
        assertThat(read(dir, file("ffffffffffffffff", StateStore.FORMAT_VERSION, new String[0], validRecord())))
                .isEmpty();
        // if the hash did match, the length check refuses the record
        assertSameOutcome(pad(new Cbor.Writer().array(fieldCount() + 1), fieldCount() + 1), new String[0])
                .contains("expected " + fieldCount());
    }

    // ------------------------------------------------------------ helpers

    /** A module with everything set, encoded: its record and the string table it refers to. */
    private record Encoded(byte[] record, String[] strings) {
    }

    private static Encoded encoded() throws Exception {
        ReflectiveStateOracle.Strings strings = new ReflectiveStateOracle.Strings();
        byte[] record = ReflectiveStateOracle.encode(ModuleInfoFixtures.populated("a"), strings);
        return new Encoded(record, strings.list().toArray(new String[0]));
    }

    private static byte[] validRecord() throws Exception {
        return encoded().record();
    }

    /** What follows the head of an array: {@code n} nulls, so that the length of the array fits the data. */
    private static byte[] pad(Cbor.Writer w, int n) {
        for (int i = 0; i < n + 8; i++) {
            w.nul();
        }
        return w.toByteArray();
    }

    private static java.util.Optional<StateStore.State> read(Path dir, byte[] content) throws Exception {
        Path file = dir.resolve("state.cbor");
        Files.write(file, content);
        return StateStore.read(file, VERSION, ROOT, KEY);
    }

    /**
     * Decodes {@code record} with the new and with the reflective decoder: both must fail, with the same exception
     * class and message, which is returned. (The reflective one is the reference.)
     */
    private static org.assertj.core.api.AbstractStringAssert<?> assertSameOutcome(byte[] record, String[] strings)
            throws Exception {
        return assertSameOutcome(record, strings, true);
    }

    private static org.assertj.core.api.AbstractStringAssert<?> assertSameOutcome(byte[] record, String[] strings,
            boolean sameMessage) throws Exception {
        Throwable expected = null;
        try {
            ReflectiveStateOracle.decode(new Cbor.Reader(record), strings);
        } catch (RuntimeException e) {
            expected = e;
        }
        assertThat(expected).as("the reflective decoder fails").isNotNull();

        byte[] data = file(schema(), StateStore.FORMAT_VERSION, strings, record);
        Throwable actual = null;
        Path file = null;
        try {
            file = Files.createTempFile("state-corruption", ".cbor");
            Files.write(file, data);
            StateStore.State state = StateStore.read(file, VERSION, ROOT, KEY).orElseThrow();
            state.module(0);
        } catch (RuntimeException e) {
            actual = e;
        } finally {
            if (file != null) {
                Files.deleteIfExists(file);
            }
        }
        assertThat(actual).as("the hand-written decoder fails").isNotNull();
        assertThat(actual.getClass()).isEqualTo(expected.getClass());
        if (sameMessage) {
            // (the offsets in messages are the position in the data: the record alone here, the whole file there)
            assertThat(String.valueOf(actual.getMessage()).replaceAll("offset \\d+", "offset N"))
                    .isEqualTo(String.valueOf(expected.getMessage()).replaceAll("offset \\d+", "offset N"));
        }
        return assertThat(String.valueOf(actual.getMessage()));
    }
}
