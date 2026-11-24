package com.arte.app.web.aspect;

import com.arte.core.pojo.PageView;
import com.arte.core.pojo.ResultContext;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.http.codec.multipart.FilePart;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;
import static org.mockito.MockMakers.PROXY;

public class WebAspectTest {

    private final WebAspect aspect = new WebAspect();

    @Test
    public void shouldSummarizeMultipartMetadataWithoutReadingContent() {
        FilePart file = mock(FilePart.class, withSettings().mockMaker(PROXY));
        when(file.name()).thenReturn("file");

        String summary = summarizeValue(file);

        assertEquals("FilePart{name=file}", summary);
        verify(file).name();
        verifyNoMoreInteractions(file);
    }

    @Test
    public void shouldIgnoreBinaryAndStreamValues() {
        assertEquals("", summarizeValue((Object) new byte[]{1, 2, 3}));
        assertEquals("", summarizeValue(new ByteArrayInputStream(new byte[]{1, 2, 3})));
        assertEquals("", summarizeValue(new ByteArrayResource(new byte[]{1, 2, 3})));
    }

    @Test
    public void shouldIgnoreUnserializableValueAndKeepOtherArguments() {
        assertEquals("", summarizeValue(new BeanWithFailingGetter()));

        String summary = ReflectionTestUtils.invokeMethod(
                aspect, "summarizeArguments", (Object) new Object[]{new BeanWithFailingGetter(), "visible"});

        assertEquals("[visible]", summary);
    }

    @Test
    public void shouldNotSerializeBinaryResponseBody() {
        ResponseEntity<ByteArrayResource> response = ResponseEntity.ok(
                new ByteArrayResource(new byte[]{1, 2, 3}));

        String summary = ReflectionTestUtils.invokeMethod(aspect, "summarizeResult", response);

        assertEquals("ResponseEntity{status=200 OK}", summary);
    }

    @Test
    public void shouldSummarizeResultContextData() {
        String summary = ReflectionTestUtils.invokeMethod(aspect, "summarizeResult",
                ResultContext.success(new ArrayList<>(List.of("first", "second"))));

        assertEquals("{code=100000, success=true, data=ArrayList{size=2}}", summary);
    }

    @Test
    public void shouldSummarizePageMetadataWithoutReadingRecords() {
        var page = new PageView<String>() {
            @Override
            public List<String> getRecords() {
                throw new IllegalStateException("records must not be read for log summaries");
            }
        };
        page.setCurrent(2);
        page.setSize(10);
        page.setTotal(15);

        String summary = ReflectionTestUtils.invokeMethod(aspect, "summarizeResult", page);

        assertEquals("{code=100000, success=true, page=Page{current=2, size=10, total=15}}", summary);
    }

    private String summarizeValue(Object value) {
        return ReflectionTestUtils.invokeMethod(aspect, "summarizeValue", value);
    }

    public static class BeanWithFailingGetter {

        private final String value = "value";
        private final String name = "readable";

        public String getValue() {
            throw new IllegalStateException("cannot read value");
        }

        public String getName() {
            return name;
        }
    }
}
