package com.dotran.oms.core.rest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import jakarta.validation.Constraint;
import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import jakarta.validation.Payload;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.ServletWebRequest;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("GlobalExceptionHandler: a refused form never logs what was typed")
class GlobalExceptionHandlerValidationTest {

    private static final String TYPED = "lan-secret";
    private static final String PHONE = "0901234567";

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new FormController()).setControllerAdvice(handler).build();
    private final Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    @Test
    @DisplayName("Real validator: one WARN with the field and the rule, the answer as before")
    void oneField() throws Exception {
        mvc.perform(post("/forms").contentType(MediaType.APPLICATION_JSON).content("{\"email\": \"" + TYPED + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Validation failed"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/forms"))
                .andExpect(jsonPath("$.code").doesNotExist())
                .andExpect(jsonPath("$.errors.length()").value(1))
                .andExpect(jsonPath("$.errors[0]").value("email: must be an e-mail"));

        assertThat(line()).isEqualTo("Validation failed: email [Email]");
    }

    @Test
    @DisplayName("Real validator: nested list, map key, record, two rules on one field, a rule on the whole form")
    void everyShape() throws Exception {
        mvc.perform(post("/forms").contentType(MediaType.APPLICATION_JSON).content("""
                        {"name": "lan-secret",
                         "items": [{"label": "ok", "tags": [{"text": "lan-secret"}]}, {"label": " "}],
                         "contacts": {"0901234567": {"text": "lan-secret"}, "a]lan-secret[b": {"text": "lan-secret"}},
                         "first": "lan-secret", "second": "other"}"""))
                .andExpect(status().isBadRequest())
                // The fields only: the rule on the whole form is logged, not answered.
                .andExpect(jsonPath("$.errors.length()").value(6))
                .andExpect(jsonPath("$.errors", hasItem("items[1].label: must not be blank")));

        assertThat(line()).startsWith("Validation failed: ")
                .contains("name [Size]", "name [Pattern]", "items[].text [Size]", "items[].label [NotBlank]",
                        "contacts[].text [Size]", "[SameValues]");
    }

    @Test
    @DisplayName("Query object: a wrong type, whose default message quotes the input")
    void wrongTypeInQuery() throws Exception {
        mvc.perform(get("/forms").param("size", TYPED)).andExpect(status().isBadRequest());

        assertThat(line()).isEqualTo("Validation failed: size [typeMismatch]");
    }

    @Test
    @DisplayName("Everything between the first [ and the last ] goes, whatever the key holds")
    void mapKeys() {
        refuse(field("contacts[" + PHONE + "]", "Size"), field("contacts[a].lan-secret[b]", "Size"),
                field("contacts[x]lan-secret[y].text", "Size"), field("contacts[lan-secret", "Size"));

        assertThat(line()).isEqualTo(
                "Validation failed: contacts[] [Size], contacts[] [Size], contacts[].text [Size], contacts[] [Size]");
    }

    @Test
    @DisplayName("No rule name → a fixed word, never the message")
    void noCode() {
        refuse(new FieldError("form", "name", TYPED, false, null, null, "bad value " + TYPED),
                new ObjectError("form", null, null, "bad form " + TYPED));

        assertThat(line()).isEqualTo("Validation failed: name [invalid], [invalid]");
    }

    @Test
    @DisplayName("A line break cannot start a new log line")
    void lineBreak() {
        refuse(field("na\nme", "Si\r\nze"));

        assertThat(line()).isEqualTo("Validation failed: na\\u000ame [Si\\u000d\\u000aze]");
    }

    @Test
    @DisplayName("At most 20 failures, whole-form rules counted, then how many more")
    void many() {
        refuse(IntStream.rangeClosed(1, 20).mapToObj(i -> field("f" + i, "Size")).toArray(ObjectError[]::new));
        assertThat(line()).endsWith("f20 [Size]").doesNotContain("more");

        appender.list.clear();
        ObjectError[] errors = IntStream.rangeClosed(1, 22).mapToObj(i -> field("f" + i, "Size")).toArray(ObjectError[]::new);
        errors[0] = new ObjectError("form", new String[]{"SameValues"}, null, TYPED);
        refuse(errors);
        assertThat(line()).startsWith("Validation failed: [SameValues], f2 [Size]").endsWith("f20 [Size], +2 more");
    }

    /** The only log line, which must hold no typed value in its message, arguments or stack trace. */
    private String line() {
        assertThat(appender.list).hasSize(1);
        ILoggingEvent event = appender.list.get(0);
        String everything = event.getFormattedMessage() + Arrays.toString(event.getArgumentArray())
                + (event.getThrowableProxy() == null ? "" : ThrowableProxyUtil.asString(event.getThrowableProxy()));
        assertThat(everything).doesNotContain(TYPED, PHONE);
        assertThat(event.getLevel()).isEqualTo(Level.WARN);
        assertThat(event.getThrowableProxy()).isNull();
        return event.getFormattedMessage();
    }

    private static FieldError field(String path, String code) {
        return new FieldError("form", path, TYPED, false, new String[]{code + ".form." + path, code}, null, "rejected " + TYPED);
    }

    private void refuse(ObjectError... errors) {
        BeanPropertyBindingResult result = new BeanPropertyBindingResult(new Object(), "form");
        List.of(errors).forEach(result::addError);
        ResponseEntity<Object> answer = handler.handleMethodArgumentNotValid(
                new MethodArgumentNotValidException(parameter(), result), new HttpHeaders(), HttpStatus.BAD_REQUEST,
                new ServletWebRequest(new MockHttpServletRequest("POST", "/forms")));
        assertThat(answer).isNotNull();
        assertThat(answer.getStatusCode().value()).isEqualTo(400);
    }

    private static MethodParameter parameter() {
        try {
            return new MethodParameter(FormController.class.getDeclaredMethod("create", Form.class), 0);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }

    @RestController
    static class FormController {

        @PostMapping("/forms")
        void create(@Valid @RequestBody Form form) {
        }

        @GetMapping("/forms")
        void search(@Valid Query query) {
        }
    }

    @SameValues
    record Form(@Size(max = 3) @Pattern(regexp = "[A-Z]*") String name,
                @Email(message = "must be an e-mail") String email,
                List<@Valid Item> items,
                Map<String, @Valid Tag> contacts,
                String first, String second) {
    }

    record Item(@NotBlank(message = "must not be blank") String label, List<@Valid Tag> tags) {
    }

    record Tag(@Size(max = 3) String text) {
    }

    @Getter
    @Setter
    static class Query {
        @Max(50)
        private Integer size;
    }

    @Target(ElementType.TYPE)
    @Retention(RetentionPolicy.RUNTIME)
    @Constraint(validatedBy = SameValuesValidator.class)
    @interface SameValues {
        String message() default "must be the same";

        Class<?>[] groups() default {};

        Class<? extends Payload>[] payload() default {};
    }

    public static class SameValuesValidator implements ConstraintValidator<SameValues, Form> {
        @Override
        public boolean isValid(Form form, ConstraintValidatorContext context) {
            return java.util.Objects.equals(form.first(), form.second());
        }
    }
}
