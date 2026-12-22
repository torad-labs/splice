package splice.codemode.nativehost.grpc

import com.google.protobuf.ByteString
import com.google.protobuf.DescriptorProtos
import com.google.protobuf.Descriptors
import com.google.protobuf.DynamicMessage
import io.grpc.MethodDescriptor
import java.io.InputStream
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

private const val NATIVE_GRPC_DESCRIPTOR_SHA: String =
    "a0c4d013c7d92a75c2bd74f9d5d754803896f1bfea6c24f4d47a30e2b5ca7557"

/** Uses the exact official 0.179.0 schema, including proto3 optional-field presence. */
internal object NativeGrpcWire {
    private val descriptor: Descriptors.FileDescriptor by lazy {
        val resource = "/splice/codemode/native/grpc/codex.code_mode.v1.desc"
        val bytes = requireNotNull(javaClass.getResourceAsStream(resource)) { "Missing native gRPC schema" }
            .use(InputStream::readAllBytes)
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        check(digest == NATIVE_GRPC_DESCRIPTOR_SHA) { "Native gRPC schema identity mismatch" }
        val file = DescriptorProtos.FileDescriptorSet.parseFrom(bytes).fileList.single()
        check(file.`package` == "codex.code_mode.v1") { "Native gRPC schema package mismatch" }
        Descriptors.FileDescriptor.buildFrom(file, emptyArray())
    }
    private val methods = ConcurrentHashMap<String, MethodDescriptor<DynamicMessage, DynamicMessage>>()

    fun message(type: String, fields: Map<String, Any?> = emptyMap()): DynamicMessage {
        val schema = requireNotNull(descriptor.findMessageTypeByName(type)) { "Unknown native gRPC message: $type" }
        val builder = DynamicMessage.newBuilder(schema)
        fields.forEach { (name, value) ->
            if (value == null) return@forEach
            val field = requireNotNull(schema.findFieldByName(name)) { "Unknown native gRPC field: $type.$name" }
            assign(builder, field, value)
        }
        return builder.build()
    }

    /** Absent optional fields return null; ordinary scalar defaults remain visible. */
    fun value(message: DynamicMessage, field: String): Any? {
        val schema =
            requireNotNull(message.descriptorForType.findFieldByName(field)) { "Unknown native gRPC field: $field" }
        return if (schema.hasPresence() && !message.hasField(schema)) null else message.getField(schema)
    }

    fun method(name: String): MethodDescriptor<DynamicMessage, DynamicMessage> = methods.computeIfAbsent(name) {
        val service = requireNotNull(descriptor.findServiceByName("CodeModeHost"))
        val rpc = requireNotNull(service.findMethodByName(name)) { "Unknown native gRPC method: $name" }
        check(!rpc.isClientStreaming) { "Unexpected client-streaming native gRPC method" }
        val type = if (rpc.isServerStreaming) {
            MethodDescriptor.MethodType.SERVER_STREAMING
        } else {
            MethodDescriptor.MethodType.UNARY
        }
        MethodDescriptor.newBuilder<DynamicMessage, DynamicMessage>()
            .setFullMethodName(MethodDescriptor.generateFullMethodName(service.fullName, name))
            .setType(type)
            .setRequestMarshaller(marshaller(rpc.inputType))
            .setResponseMarshaller(marshaller(rpc.outputType))
            .build()
    }

    private fun <T : Any> assign(
        builder: DynamicMessage.Builder,
        field: Descriptors.FieldDescriptor,
        value: T,
    ) {
        if (field.isRepeated) {
            val values = value as? List<*> ?: error("Invalid native gRPC repeated field: ${field.fullName}")
            values.forEach { builder.addRepeatedField(field, NativeGrpcValues.scalar(field, requireNotNull(it))) }
        } else {
            builder.setField(field, NativeGrpcValues.scalar(field, value))
        }
    }

    private fun marshaller(schema: Descriptors.Descriptor): MethodDescriptor.Marshaller<DynamicMessage> =
        object : MethodDescriptor.Marshaller<DynamicMessage> {
            override fun stream(value: DynamicMessage): InputStream = value.toByteString().newInput()
            override fun parse(stream: InputStream): DynamicMessage = DynamicMessage.parseFrom(schema, stream)
        }
}

/** Convert reflection inputs without erasing unsigned integer bits or protobuf enum identities. */
internal object NativeGrpcValues {
    fun <T : Any> scalar(field: Descriptors.FieldDescriptor, value: T): Any = when (field.javaType) {
        Descriptors.FieldDescriptor.JavaType.ENUM -> enumeration(field, value)
        Descriptors.FieldDescriptor.JavaType.BYTE_STRING -> if (value is ByteArray) {
            ByteString.copyFrom(
                value,
            )
        } else {
            value
        }
        Descriptors.FieldDescriptor.JavaType.LONG -> long(field, value)
        Descriptors.FieldDescriptor.JavaType.INT, Descriptors.FieldDescriptor.JavaType.DOUBLE,
        Descriptors.FieldDescriptor.JavaType.FLOAT,
        -> number(field, value)
        Descriptors.FieldDescriptor.JavaType.BOOLEAN, Descriptors.FieldDescriptor.JavaType.STRING,
        Descriptors.FieldDescriptor.JavaType.MESSAGE,
        -> value
    }

    private fun <T : Any> enumeration(field: Descriptors.FieldDescriptor, value: T): Descriptors.EnumValueDescriptor =
        when (value) {
            is Descriptors.EnumValueDescriptor -> value
            is String -> requireNotNull(field.enumType.findValueByName(value)) {
                "Unknown native gRPC enum value: $value"
            }
            is Number -> requireNotNull(field.enumType.findValueByNumber(value.toInt()))
            else -> error("Invalid native gRPC enum value")
        }

    private fun <T : Any> long(field: Descriptors.FieldDescriptor, value: T): Long = when (value) {
        is ULong -> value.toLong()
        is Number -> value.toLong()
        else -> error("Invalid native gRPC integer field: ${field.fullName}")
    }

    private fun <T : Any> number(field: Descriptors.FieldDescriptor, value: T): Number {
        val number = value as? Number ?: error("Invalid native gRPC numeric field: ${field.fullName}")
        return when (field.javaType) {
            Descriptors.FieldDescriptor.JavaType.INT -> number.toInt()
            Descriptors.FieldDescriptor.JavaType.DOUBLE -> number.toDouble()
            Descriptors.FieldDescriptor.JavaType.FLOAT -> number.toFloat()
            Descriptors.FieldDescriptor.JavaType.LONG,
            Descriptors.FieldDescriptor.JavaType.BOOLEAN,
            Descriptors.FieldDescriptor.JavaType.STRING,
            Descriptors.FieldDescriptor.JavaType.BYTE_STRING,
            Descriptors.FieldDescriptor.JavaType.ENUM,
            Descriptors.FieldDescriptor.JavaType.MESSAGE,
            -> error("Invalid native gRPC numeric field: ${field.fullName}")
        }
    }
}
