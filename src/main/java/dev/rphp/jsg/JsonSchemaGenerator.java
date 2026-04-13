package dev.rphp.jsg;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.lang.annotation.Annotation;
import java.lang.reflect.AnnotatedElement;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.temporal.Temporal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Generates JSON Schema (Draft 2020-12) from Java DTO types.
 * Supports regular classes and records.
 */
public final class JsonSchemaGenerator {

    private static final String DRAFT_2020_12 = "https://json-schema.org/draft/2020-12/schema";
    private static final String OPENAPI_SCHEMA_ANNOTATION = "io.swagger.v3.oas.annotations.media.Schema";

    private final JsonNodeFactory json;

    public JsonSchemaGenerator() {
        this(new ObjectMapper());
    }

    public JsonSchemaGenerator(ObjectMapper objectMapper) {
        this.json = objectMapper.getNodeFactory();
    }

    public ObjectNode generateSchema(Class<?> dtoType) {
        Objects.requireNonNull(dtoType, "dtoType");

        GenerationContext context = new GenerationContext();
        ObjectNode schema = objectSchema(dtoType, context, true);
        schema.put("$schema", DRAFT_2020_12);

        if (!context.definitions.isEmpty()) {
            ObjectNode defs = json.objectNode();
            for (Map.Entry<Class<?>, ObjectNode> entry : context.definitions.entrySet()) {
                defs.set(context.definitionNames.get(entry.getKey()), entry.getValue());
            }
            schema.set("$defs", defs);
        }

        return schema;
    }

    private ObjectNode objectSchema(Class<?> type, GenerationContext context, boolean root) {
        if (!root) {
            String defName = context.definitionNames.computeIfAbsent(type, this::definitionNameFor);

            if (context.inProgress.contains(type) || context.definitions.containsKey(type)) {
                return refNode(defName);
            }

            context.inProgress.add(type);
            ObjectNode definition = createObjectSchema(type, context);
            context.inProgress.remove(type);
            context.definitions.put(type, definition);
            return refNode(defName);
        }

        return createObjectSchema(type, context);
    }

    private ObjectNode createObjectSchema(Class<?> type, GenerationContext context) {
        ObjectNode schema = json.objectNode();
        schema.put("type", "object");

        Annotation schemaAnnotation = findOpenApiSchemaAnnotation(type);
        if (schemaAnnotation != null) {
            applyOpenApiSchemaMetadata(schema, schemaAnnotation);
        }

        ObjectNode properties = json.objectNode();
        ArrayNode requiredArray = json.arrayNode();

        for (PropertyMeta property : readProperties(type)) {
            ObjectNode propertySchema = schemaForType(property.rawClass, property.genericType, context);
            applyConstraints(propertySchema, property);

            boolean required = isRequired(property);
            boolean nullable = isNullable(property, required);
            ObjectNode finalized = nullable ? nullable(propertySchema) : propertySchema;

            properties.set(property.jsonName, finalized);
            if (required) {
                requiredArray.add(property.jsonName);
            }
        }

        schema.set("properties", properties);
        if (!requiredArray.isEmpty()) {
            schema.set("required", requiredArray);
        }
        schema.put("additionalProperties", false);
        return schema;
    }

    private ObjectNode schemaForType(Class<?> rawClass, Type declaredType, GenerationContext context) {
        if (rawClass.isEnum()) {
            ObjectNode enumSchema = json.objectNode();
            enumSchema.put("type", "string");
            ArrayNode values = json.arrayNode();
            for (Object c : rawClass.getEnumConstants()) {
                values.add(c.toString());
            }
            enumSchema.set("enum", values);
            return enumSchema;
        }

        if (rawClass == String.class || rawClass == Character.class || rawClass == char.class || rawClass == UUID.class) {
            return typeNode("string");
        }

        if (rawClass == boolean.class || rawClass == Boolean.class) {
            return typeNode("boolean");
        }

        if (rawClass == byte.class || rawClass == Byte.class
            || rawClass == short.class || rawClass == Short.class
            || rawClass == int.class || rawClass == Integer.class
            || rawClass == long.class || rawClass == Long.class
            || rawClass == BigInteger.class) {
            return typeNode("integer");
        }

        if (rawClass == float.class || rawClass == Float.class
            || rawClass == double.class || rawClass == Double.class
            || rawClass == BigDecimal.class) {
            return typeNode("number");
        }

        if (Temporal.class.isAssignableFrom(rawClass)) {
            ObjectNode dateNode = typeNode("string");
            dateNode.put("format", "date-time");
            return dateNode;
        }

        if (rawClass.isArray()) {
            ObjectNode arraySchema = typeNode("array");
            arraySchema.set("items", schemaForType(rawClass.componentType(), rawClass.componentType(), context));
            return arraySchema;
        }

        if (declaredType instanceof GenericArrayType genericArrayType) {
            Type componentType = genericArrayType.getGenericComponentType();
            Class<?> componentClass = rawClassFor(componentType);
            ObjectNode arraySchema = typeNode("array");
            arraySchema.set("items", schemaForType(componentClass, componentType, context));
            return arraySchema;
        }

        if (Optional.class.isAssignableFrom(rawClass)) {
            Type wrapped = firstTypeArgument(declaredType).orElse(Object.class);
            ObjectNode wrappedSchema = schemaForType(rawClassFor(wrapped), wrapped, context);
            return nullable(wrappedSchema);
        }

        if (Collection.class.isAssignableFrom(rawClass)) {
            Type itemType = firstTypeArgument(declaredType).orElse(Object.class);
            Class<?> itemClass = rawClassFor(itemType);
            ObjectNode arraySchema = typeNode("array");
            arraySchema.set("items", schemaForType(itemClass, itemType, context));
            return arraySchema;
        }

        if (Map.class.isAssignableFrom(rawClass)) {
            Type valueType = secondTypeArgument(declaredType).orElse(Object.class);
            Class<?> valueClass = rawClassFor(valueType);
            ObjectNode objectNode = typeNode("object");
            objectNode.set("additionalProperties", schemaForType(valueClass, valueType, context));
            return objectNode;
        }

        if (rawClass == Object.class) {
            return json.objectNode();
        }

        return objectSchema(rawClass, context, false);
    }

    private void applyConstraints(ObjectNode schema, PropertyMeta property) {
        JsonPropertyDescription description = property.find(JsonPropertyDescription.class);
        if (description != null && !description.value().isBlank()) {
            schema.put("description", description.value());
        }

        JsonProperty jsonProperty = property.find(JsonProperty.class);
        if (jsonProperty != null && !jsonProperty.defaultValue().isBlank()) {
            schema.put("default", jsonProperty.defaultValue());
        }

        applyOpenApiPropertyConstraints(schema, property);
        applyJakartaConstraints(schema, property);
    }

    private void applyOpenApiPropertyConstraints(ObjectNode schema, PropertyMeta property) {
        Annotation openApiSchema = property.findByName(OPENAPI_SCHEMA_ANNOTATION);
        if (openApiSchema == null) {
            return;
        }

        copyIfExplicit(openApiSchema, "description", value -> schema.put("description", value.toString()));
        copyIfExplicit(openApiSchema, "title", value -> schema.put("title", value.toString()));
        copyIfExplicit(openApiSchema, "format", value -> schema.put("format", value.toString()));
        copyIfExplicit(openApiSchema, "pattern", value -> schema.put("pattern", value.toString()));
        copyIfExplicit(openApiSchema, "defaultValue", value -> schema.put("default", value.toString()));
        copyIfExplicit(openApiSchema, "example", value -> schema.set("examples", json.arrayNode().add(value.toString())));
        copyIfExplicit(openApiSchema, "deprecated", value -> schema.put("deprecated", (Boolean) value));

        copyIfExplicit(openApiSchema, "minLength", value -> schema.put("minLength", ((Number) value).intValue()));
        copyIfExplicit(openApiSchema, "maxLength", value -> schema.put("maxLength", ((Number) value).intValue()));
        copyIfExplicit(openApiSchema, "minItems", value -> schema.put("minItems", ((Number) value).intValue()));
        copyIfExplicit(openApiSchema, "maxItems", value -> schema.put("maxItems", ((Number) value).intValue()));
        copyIfExplicit(openApiSchema, "minProperties", value -> schema.put("minProperties", ((Number) value).intValue()));
        copyIfExplicit(openApiSchema, "maxProperties", value -> schema.put("maxProperties", ((Number) value).intValue()));

        copyIfExplicit(openApiSchema, "minimum", value -> schema.put("minimum", new BigDecimal(value.toString())));
        copyIfExplicit(openApiSchema, "maximum", value -> schema.put("maximum", new BigDecimal(value.toString())));

        copyIfExplicit(openApiSchema, "exclusiveMinimum", value -> {
            if (Boolean.TRUE.equals(value) && schema.has("minimum")) {
                schema.put("exclusiveMinimum", schema.get("minimum").decimalValue());
                schema.remove("minimum");
            }
        });

        copyIfExplicit(openApiSchema, "exclusiveMaximum", value -> {
            if (Boolean.TRUE.equals(value) && schema.has("maximum")) {
                schema.put("exclusiveMaximum", schema.get("maximum").decimalValue());
                schema.remove("maximum");
            }
        });

        copyIfExplicit(openApiSchema, "allowableValues", value -> {
            String[] values = (String[]) value;
            if (values.length > 0) {
                ArrayNode enumValues = json.arrayNode();
                for (String allowed : values) {
                    enumValues.add(allowed);
                }
                schema.set("enum", enumValues);
            }
        });
    }

    private void applyOpenApiSchemaMetadata(ObjectNode schema, Annotation openApiSchema) {
        copyIfExplicit(openApiSchema, "description", value -> schema.put("description", value.toString()));
        copyIfExplicit(openApiSchema, "title", value -> schema.put("title", value.toString()));
        copyIfExplicit(openApiSchema, "deprecated", value -> schema.put("deprecated", (Boolean) value));
    }

    private void applyJakartaConstraints(ObjectNode schema, PropertyMeta property) {
        if (property.hasByName("jakarta.validation.constraints.NotBlank")) {
            schema.put("minLength", Math.max(1, schema.path("minLength").asInt(0)));
        }

        if (property.hasByName("jakarta.validation.constraints.NotEmpty")) {
            if (isStringLike(property.rawClass)) {
                schema.put("minLength", Math.max(1, schema.path("minLength").asInt(0)));
            } else if (isArrayLike(property.rawClass)) {
                schema.put("minItems", Math.max(1, schema.path("minItems").asInt(0)));
            } else if (Map.class.isAssignableFrom(property.rawClass)) {
                schema.put("minProperties", Math.max(1, schema.path("minProperties").asInt(0)));
            }
        }

        Annotation size = property.findByName("jakarta.validation.constraints.Size");
        if (size != null) {
            Integer min = readIntAnnotationValue(size, "min");
            Integer max = readIntAnnotationValue(size, "max");
            if (min == null || max == null) {
                min = 0;
                max = Integer.MAX_VALUE;
            }

            if (isStringLike(property.rawClass)) {
                if (min > 0) {
                    schema.put("minLength", min);
                }
                if (max < Integer.MAX_VALUE) {
                    schema.put("maxLength", max);
                }
            } else if (isArrayLike(property.rawClass)) {
                if (min > 0) {
                    schema.put("minItems", min);
                }
                if (max < Integer.MAX_VALUE) {
                    schema.put("maxItems", max);
                }
            } else if (Map.class.isAssignableFrom(property.rawClass)) {
                if (min > 0) {
                    schema.put("minProperties", min);
                }
                if (max < Integer.MAX_VALUE) {
                    schema.put("maxProperties", max);
                }
            }
        }

        Annotation min = property.findByName("jakarta.validation.constraints.Min");
        if (min != null) {
            Long value = readLongValueAnnotation(min);
            if (value != null) {
                schema.put("minimum", value);
            }
        }

        Annotation max = property.findByName("jakarta.validation.constraints.Max");
        if (max != null) {
            Long value = readLongValueAnnotation(max);
            if (value != null) {
                schema.put("maximum", value);
            }
        }

        Annotation decimalMin = property.findByName("jakarta.validation.constraints.DecimalMin");
        if (decimalMin != null) {
            String value = readDecimalConstraintValue(decimalMin);
            if (value != null) {
                BigDecimal decimalValue = new BigDecimal(value);
                boolean inclusive = readDecimalConstraintInclusive(decimalMin);
                if (inclusive) {
                    schema.put("minimum", decimalValue);
                } else {
                    schema.put("exclusiveMinimum", decimalValue);
                }
            }
        }

        Annotation decimalMax = property.findByName("jakarta.validation.constraints.DecimalMax");
        if (decimalMax != null) {
            String value = readDecimalConstraintValue(decimalMax);
            if (value != null) {
                BigDecimal decimalValue = new BigDecimal(value);
                boolean inclusive = readDecimalConstraintInclusive(decimalMax);
                if (inclusive) {
                    schema.put("maximum", decimalValue);
                } else {
                    schema.put("exclusiveMaximum", decimalValue);
                }
            }
        }

        if (property.hasByName("jakarta.validation.constraints.Positive")) {
            schema.put("exclusiveMinimum", BigDecimal.ZERO);
        }
        if (property.hasByName("jakarta.validation.constraints.PositiveOrZero")) {
            schema.put("minimum", BigDecimal.ZERO);
        }
        if (property.hasByName("jakarta.validation.constraints.Negative")) {
            schema.put("exclusiveMaximum", BigDecimal.ZERO);
        }
        if (property.hasByName("jakarta.validation.constraints.NegativeOrZero")) {
            schema.put("maximum", BigDecimal.ZERO);
        }

        Annotation pattern = property.findByName("jakarta.validation.constraints.Pattern");
        if (pattern != null) {
            String regexp = readPatternRegexp(pattern);
            if (regexp != null) {
                schema.put("pattern", regexp);
            }
        }

        if (property.hasByName("jakarta.validation.constraints.Email")) {
            schema.put("format", "email");
        }
    }

    private boolean isRequired(PropertyMeta property) {
        if (property.rawClass.isPrimitive()) {
            return true;
        }

        JsonProperty jsonProperty = property.find(JsonProperty.class);
        if (jsonProperty != null && jsonProperty.required()) {
            return true;
        }

        Annotation schema = property.findByName(OPENAPI_SCHEMA_ANNOTATION);
        if (schema != null) {
            Object required = readAnnotationValue(schema, "required");
            if (required instanceof Boolean flag && flag) {
                return true;
            }

            Object mode = readAnnotationValue(schema, "requiredMode");
            if (mode != null && "REQUIRED".equals(mode.toString())) {
                return true;
            }
        }

        return property.hasByName("jakarta.validation.constraints.NotNull")
            || property.hasByName("jakarta.validation.constraints.NotBlank")
            || property.hasByName("jakarta.validation.constraints.NotEmpty");
    }

    private boolean isNullable(PropertyMeta property, boolean required) {
        if (Optional.class.isAssignableFrom(property.rawClass)) {
            return true;
        }

        Annotation schema = property.findByName(OPENAPI_SCHEMA_ANNOTATION);
        if (schema != null) {
            Object nullable = readAnnotationValue(schema, "nullable");
            if (nullable instanceof Boolean flag) {
                return flag;
            }
        }

        if (property.rawClass.isPrimitive()) {
            return false;
        }

        if (property.hasByName("jakarta.validation.constraints.NotNull")
            || property.hasByName("jakarta.validation.constraints.NotBlank")
            || property.hasByName("jakarta.validation.constraints.NotEmpty")) {
            return false;
        }

        return !required;
    }

    private List<PropertyMeta> readProperties(Class<?> type) {
        if (type.isRecord()) {
            return readRecordProperties(type);
        }
        return readClassProperties(type);
    }

    private List<PropertyMeta> readRecordProperties(Class<?> type) {
        List<PropertyMeta> properties = new ArrayList<>();
        for (RecordComponent component : type.getRecordComponents()) {
            List<AnnotatedElement> elements = new ArrayList<>();
            elements.add(component);
            elements.add(component.getAccessor());

            try {
                Field backingField = type.getDeclaredField(component.getName());
                elements.add(backingField);
            } catch (NoSuchFieldException ignored) {
                // Accessor + component annotations are enough for records.
            }

            String name = resolveJsonName(component.getName(), elements);
            properties.add(new PropertyMeta(
                name,
                rawClassFor(component.getGenericType()),
                component.getGenericType(),
                elements
            ));
        }
        return properties;
    }

    private List<PropertyMeta> readClassProperties(Class<?> type) {
        Map<String, PropertyMeta> discovered = new LinkedHashMap<>();
        Deque<Class<?>> hierarchy = new ArrayDeque<>();

        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            hierarchy.addFirst(current);
        }

        for (Class<?> current : hierarchy) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || Modifier.isTransient(field.getModifiers())) {
                    continue;
                }

                List<AnnotatedElement> elements = new ArrayList<>();
                elements.add(field);

                Method getter = findGetter(type, field);
                if (getter != null) {
                    elements.add(getter);
                }

                String jsonName = resolveJsonName(field.getName(), elements);
                discovered.put(jsonName, new PropertyMeta(
                    jsonName,
                    rawClassFor(field.getGenericType()),
                    field.getGenericType(),
                    elements
                ));
            }
        }

        return new ArrayList<>(discovered.values());
    }
    private Method findGetter(Class<?> owner, Field field) {
        String fieldName = field.getName();
        String suffix = fieldName.substring(0, 1).toUpperCase(Locale.ROOT) + fieldName.substring(1);
        List<String> names = List.of("get" + suffix, "is" + suffix);

        for (String candidate : names) {
            try {
                Method method = owner.getMethod(candidate);
                if (!Modifier.isStatic(method.getModifiers()) && method.getParameterCount() == 0) {
                    return method;
                }
            } catch (NoSuchMethodException ignored) {
                // Ignore and try next getter candidate.
            }
        }

        return null;
    }

    private String resolveJsonName(String fallbackName, List<AnnotatedElement> elements) {
        for (AnnotatedElement element : elements) {
            JsonProperty property = element.getAnnotation(JsonProperty.class);
            if (property != null && !property.value().isBlank()) {
                return property.value();
            }
        }
        return fallbackName;
    }

    private Optional<Type> firstTypeArgument(Type type) {
        if (type instanceof ParameterizedType parameterizedType && parameterizedType.getActualTypeArguments().length > 0) {
            return Optional.of(parameterizedType.getActualTypeArguments()[0]);
        }
        return Optional.empty();
    }

    private Optional<Type> secondTypeArgument(Type type) {
        if (type instanceof ParameterizedType parameterizedType && parameterizedType.getActualTypeArguments().length > 1) {
            return Optional.of(parameterizedType.getActualTypeArguments()[1]);
        }
        return Optional.empty();
    }

    private Class<?> rawClassFor(Type type) {
        if (type instanceof Class<?> c) {
            return c;
        }
        if (type instanceof ParameterizedType p) {
            Type raw = p.getRawType();
            if (raw instanceof Class<?> c) {
                return c;
            }
        }
        if (type instanceof GenericArrayType g) {
            Class<?> component = rawClassFor(g.getGenericComponentType());
            return java.lang.reflect.Array.newInstance(component, 0).getClass();
        }
        return Object.class;
    }

    private ObjectNode nullable(ObjectNode target) {
        ObjectNode wrapper = json.objectNode();
        ArrayNode anyOf = json.arrayNode();
        anyOf.add(target);
        anyOf.add(typeNode("null"));
        wrapper.set("anyOf", anyOf);
        return wrapper;
    }

    private ObjectNode refNode(String defName) {
        ObjectNode ref = json.objectNode();
        ref.put("$ref", "#/$defs/" + defName);
        return ref;
    }

    private ObjectNode typeNode(String type) {
        ObjectNode node = json.objectNode();
        node.put("type", type);
        return node;
    }

    private Annotation findOpenApiSchemaAnnotation(Class<?> type) {
        for (Annotation annotation : type.getAnnotations()) {
            if (annotation.annotationType().getName().equals(OPENAPI_SCHEMA_ANNOTATION)) {
                return annotation;
            }
        }
        return null;
    }

    private String definitionNameFor(Class<?> type) {
        return type.getName().replace('.', '_').replace('$', '_');
    }

    private boolean isArrayLike(Class<?> type) {
        return type.isArray() || Collection.class.isAssignableFrom(type);
    }

    private boolean isStringLike(Class<?> type) {
        return type == String.class || CharSequence.class.isAssignableFrom(type);
    }

    private void copyIfExplicit(Annotation annotation, String attribute, Consumer<Object> consumer) {
        try {
            Method method = annotation.annotationType().getMethod(attribute);
            Object value = method.invoke(annotation);
            Object defaultValue = method.getDefaultValue();

            if (Objects.deepEquals(value, defaultValue)) {
                return;
            }
            if (value instanceof String s && s.isBlank()) {
                return;
            }

            consumer.accept(value);
        } catch (ReflectiveOperationException ignored) {
            // Attribute does not exist in this annotation version.
        }
    }

    private Object readAnnotationValue(Annotation annotation, String attribute) {
        try {
            Method method = annotation.annotationType().getMethod(attribute);
            return method.invoke(annotation);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private Integer readIntAnnotationValue(Annotation annotation, String attribute) {
        Object value = readAnnotationValue(annotation, attribute);
        return value instanceof Number n ? n.intValue() : null;
    }

    private String readDecimalConstraintValue(Annotation annotation) {
        Object value = readAnnotationValue(annotation, "value");
        return value != null ? value.toString() : null;
    }

    private boolean readDecimalConstraintInclusive(Annotation annotation) {
        Object value = readAnnotationValue(annotation, "inclusive");
        return !(value instanceof Boolean b) || b;
    }

    private String readPatternRegexp(Annotation annotation) {
        Object value = readAnnotationValue(annotation, "regexp");
        return value != null ? value.toString() : null;
    }

    private Long readLongValueAnnotation(Annotation annotation) {
        Object value = readAnnotationValue(annotation, "value");
        return value instanceof Number n ? n.longValue() : null;
    }

    private static final class GenerationContext {
        private final Map<Class<?>, ObjectNode> definitions = new LinkedHashMap<>();
        private final Map<Class<?>, String> definitionNames = new HashMap<>();
        private final Set<Class<?>> inProgress = new LinkedHashSet<>();
    }

    private record PropertyMeta(
        String jsonName,
        Class<?> rawClass,
        Type genericType,
        List<AnnotatedElement> elements
    ) {

        private <A extends Annotation> A find(Class<A> annotationType) {
            for (AnnotatedElement element : elements) {
                A annotation = element.getAnnotation(annotationType);
                if (annotation != null) {
                    return annotation;
                }
            }
            return null;
        }

        private Annotation findByName(String annotationClassName) {
            for (AnnotatedElement element : elements) {
                for (Annotation annotation : element.getAnnotations()) {
                    if (annotation.annotationType().getName().equals(annotationClassName)) {
                        return annotation;
                    }
                }
            }
            return null;
        }

        private boolean hasByName(String annotationClassName) {
            return findByName(annotationClassName) != null;
        }
    }
}
