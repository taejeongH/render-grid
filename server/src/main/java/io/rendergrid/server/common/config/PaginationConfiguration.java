package io.rendergrid.server.common.config;

import io.rendergrid.server.common.exception.BusinessException;
import io.rendergrid.server.common.exception.CommonErrorCode;
import java.util.List;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.MethodParameter;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableHandlerMethodArgumentResolver;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class PaginationConfiguration implements WebMvcConfigurer {
    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(0, new StrictPageableResolver());
    }

    public static class StrictPageableResolver extends PageableHandlerMethodArgumentResolver {
        public StrictPageableResolver() {
            setFallbackPageable(PageRequest.of(0, 20));
            setMaxPageSize(100);
        }

        @Override
        public Pageable resolveArgument(MethodParameter parameter, ModelAndViewContainer container,
                                        NativeWebRequest request, WebDataBinderFactory binderFactory) {
            validateParameter(request, "page", 0, Integer.MAX_VALUE);
            validateParameter(request, "size", 1, 100);
            return super.resolveArgument(parameter, container, request, binderFactory);
        }

        private void validateParameter(NativeWebRequest request, String name, int minimum, int maximum) {
            String[] values = request.getParameterValues(name);
            if (values == null) return;
            try {
                if (values.length != 1 || !values[0].matches("[0-9]+")) throw new NumberFormatException();
                int value = Integer.parseInt(values[0]);
                if (value < minimum || value > maximum) throw new NumberFormatException();
            } catch (NumberFormatException failure) {
                throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
            }
        }
    }
}
