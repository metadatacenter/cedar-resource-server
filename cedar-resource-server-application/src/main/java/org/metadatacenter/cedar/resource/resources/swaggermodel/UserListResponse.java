package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for the response of the users endpoint.
 *
 * <p>The endpoint returns an envelope with the users under a single key rather than a bare array,
 * so this bean names that key and points at the user description. It has no runtime role.</p>
 */
@Schema(name = "UserListResponse", description = "One page of users, ordered by identifier, or by name when q is given.")
public class UserListResponse extends org.metadatacenter.util.http.PagedListResponse {

  @Schema(name = "users", description = "The users, ordered by identifier, or by name when q is given.")
  private @Nullable List<User> users;

  public @Nullable List<User> getUsers() {
    return users;
  }

  public void setUsers(List<User> users) {
    this.users = users;
  }
}
