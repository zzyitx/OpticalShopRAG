package com.yizhaoqi.smartpai.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yizhaoqi.smartpai.model.InviteCode;
import com.yizhaoqi.smartpai.model.OrganizationTag;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.service.CustomUserDetailsService;
import com.yizhaoqi.smartpai.utils.JwtUtils;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthenticationBoundaryTest {
    @Mock JwtUtils jwt;
    @Mock CustomUserDetailsService details;
    @Mock FilterChain chain;
    @InjectMocks JwtAuthenticationFilter filter;

    @Test
    void creatorFieldsOnlyExposeTheIdentityRequiredByTheAdminPage() {
        List<HttpMessageConverter<?>> converters = new ArrayList<>();
        new WebConfig().configureMessageConverters(converters);
        ObjectMapper mapper = converters.stream().filter(MappingJackson2HttpMessageConverter.class::isInstance)
                .map(MappingJackson2HttpMessageConverter.class::cast).findFirst().orElseThrow().getObjectMapper();
        User creator = new User();
        creator.setId(3L);
        creator.setUsername("owner");
        creator.setPassword("fixture");
        creator.setRole(User.Role.ADMIN);
        creator.setOrgTags("private");
        InviteCode invite = new InviteCode();
        invite.setCreatedBy(creator);
        OrganizationTag tag = new OrganizationTag();
        tag.setCreatedBy(creator);
        for (Object value : List.of(invite, tag)) {
            var json = mapper.valueToTree(value).get("createdBy");
            assertThat(json).isEqualTo(mapper.valueToTree(Map.of("id", 3L, "username", "owner")));
        }
    }

    @Test
    void removedAccountDoesNotGetAnEmptySuccessOrFreshToken() throws Exception {
        var response = rejectLogin(new UsernameNotFoundException("missing"));
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("New-Token")).isNull();
    }

    @Test
    void infrastructureFailureIsNotMisreportedAsSuccessfulLogin() throws Exception {
        var response = rejectLogin(new IllegalStateException("internal"));
        assertThat(response.getStatus()).isEqualTo(500);
        assertThat(response.getContentAsString()).doesNotContain("internal");
    }

    private MockHttpServletResponse rejectLogin(RuntimeException failure) throws Exception {
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        request.addHeader("Authorization", "Bearer fixture");
        when(jwt.validateToken("fixture")).thenReturn(true);
        when(jwt.shouldRefreshToken("fixture")).thenReturn(true);
        when(jwt.refreshToken("fixture")).thenReturn("renewed");
        when(jwt.extractUsernameFromToken("fixture")).thenReturn("member");
        when(details.loadUserByUsername("member")).thenThrow(failure);
        filter.doFilter(request, response, chain);
        verifyNoInteractions(chain);
        return response;
    }

    @Test
    void downstreamFailuresReachTheContainer() throws Exception {
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        doThrow(new ServletException("controller")).when(chain).doFilter(request, response);
        assertThrows(ServletException.class, () -> filter.doFilter(request, response, chain));
    }
}
