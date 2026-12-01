package com.web.backend.kafka.payload;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;

import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.generic.GenericDatumWriter;
import org.apache.avro.generic.GenericRecordBuilder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.web.backend.kafka.avro.ChatMessageAvro;

class ChatMessageAvroCompatibilityTest {

    @Test
    void newReaderCanReadOldRecordsWithNoEventId() throws Exception {
        Schema oldSchema = oldSchema();
        GenericData.Record original = new GenericRecordBuilder(oldSchema)
                .set("id", "message-1").set("actionType", "EDIT").build();

        byte[] encoded = encode(oldSchema, original);
        ChatMessageAvro result = new SpecificDatumReader<ChatMessageAvro>(oldSchema, ChatMessageAvro.getClassSchema())
                .read(null, DecoderFactory.get().binaryDecoder(encoded, null));

        assertThat(result.getId()).isEqualTo("message-1");
        assertThat(result.getActionType()).isEqualTo("EDIT");
        assertThat(result.getEventId()).isNull();
    }

    @Test
    void oldReaderCanReadNewRecordsAndIgnoreEventId() throws Exception {
        Schema newSchema = ChatMessageAvro.getClassSchema();
        GenericData.Record original = new GenericRecordBuilder(newSchema)
                .set("id", "message-1").set("eventId", "event-1").build();

        byte[] encoded = encode(newSchema, original);
        GenericData.Record result = (GenericData.Record) new GenericDatumReader<>(newSchema, oldSchema())
                .read(null, DecoderFactory.get().binaryDecoder(encoded, null));

        assertThat(result.get("id").toString()).isEqualTo("message-1");
        assertThat(result.getSchema().getField("eventId")).isNull();
    }

    private Schema oldSchema() throws Exception {
        ObjectNode schema = (ObjectNode) new ObjectMapper().readTree(ChatMessageAvro.getClassSchema().toString());
        ArrayNode fields = (ArrayNode) schema.get("fields");
        for (int index = fields.size() - 1; index >= 0; index--) {
            if ("eventId".equals(fields.get(index).get("name").asText())) {
                fields.remove(index);
            }
        }
        return new Schema.Parser().parse(schema.toString());
    }

    private byte[] encode(Schema schema, GenericData.Record record) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        var encoder = EncoderFactory.get().binaryEncoder(output, null);
        new GenericDatumWriter<GenericData.Record>(schema).write(record, encoder);
        encoder.flush();
        return output.toByteArray();
    }
}
