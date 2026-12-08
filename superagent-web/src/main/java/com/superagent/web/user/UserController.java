package com.superagent.web.user;

import com.superagent.api.ApiPaths;
import com.superagent.api.ApiResponse;
import com.superagent.api.user.SaveUserIdentityRequest;
import com.superagent.api.user.SaveUserRequest;
import com.superagent.api.user.UserDto;
import com.superagent.api.user.UserIdentityDto;
import com.superagent.platform.user.UserIdentityService;
import com.superagent.platform.user.UserService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** Admin-only user provisioning endpoints (enforced by SecurityConfig). */
@RestController
public class UserController {

    private final UserService userService;
    private final UserIdentityService identityService;

    public UserController(UserService userService, UserIdentityService identityService) {
        this.userService = userService;
        this.identityService = identityService;
    }

    @GetMapping(ApiPaths.USERS)
    public ApiResponse<List<UserDto>> list() {
        return ApiResponse.ok(userService.list());
    }

    @PostMapping(ApiPaths.USERS)
    public ApiResponse<UserDto> create(@RequestBody SaveUserRequest request) {
        return ApiResponse.ok(userService.create(request));
    }

    @PutMapping(ApiPaths.USERS + "/{id}")
    public ApiResponse<UserDto> update(@PathVariable String id, @RequestBody SaveUserRequest request) {
        return ApiResponse.ok(userService.update(id, request));
    }

    @DeleteMapping(ApiPaths.USERS + "/{id}")
    public ApiResponse<Void> delete(@PathVariable String id) {
        userService.delete(id);
        return ApiResponse.empty();
    }

    @GetMapping(ApiPaths.USERS + "/{id}/identities")
    public ApiResponse<List<UserIdentityDto>> identities(@PathVariable String id) {
        return ApiResponse.ok(identityService.list(id));
    }

    @PostMapping(ApiPaths.USERS + "/{id}/identities")
    public ApiResponse<UserIdentityDto> bind(@PathVariable String id, @RequestBody SaveUserIdentityRequest request) {
        return ApiResponse.ok(identityService.bind(id, request));
    }

    /** The provider is a query parameter, not a path segment: an OIDC issuer may contain slashes. */
    @DeleteMapping(ApiPaths.USERS + "/{id}/identities")
    public ApiResponse<Void> unbind(@PathVariable String id, @RequestParam String provider) {
        identityService.unbind(id, provider);
        return ApiResponse.empty();
    }
}