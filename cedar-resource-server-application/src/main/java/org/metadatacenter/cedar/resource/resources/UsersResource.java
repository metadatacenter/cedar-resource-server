package org.metadatacenter.cedar.resource.resources;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.util.http.CedarResponse;
import com.codahale.metrics.annotation.Timed;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.metadatacenter.util.http.CedarError;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.resource.resources.swaggermodel.UserListResponse;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.exception.CedarException;
import org.metadatacenter.model.folderserver.basic.FolderServerUser;
import org.metadatacenter.model.response.FolderServerUserListResponse;
import org.metadatacenter.rest.context.CedarRequestContext;
import org.metadatacenter.server.ResourcePage;
import org.metadatacenter.server.UserServiceSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.metadatacenter.id.CedarUserId;
import jakarta.ws.rs.PathParam;
import java.util.Objects;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Optional;
import org.metadatacenter.util.http.PagedQuery;
import org.metadatacenter.util.http.PagedListResponse;
import static org.metadatacenter.constant.CedarPathParameters.PP_UUID;
import static org.metadatacenter.constant.CedarQueryParameters.QP_LIMIT;
import static org.metadatacenter.constant.CedarQueryParameters.QP_OFFSET;
import static org.metadatacenter.constant.CedarQueryParameters.QP_Q;

import static org.metadatacenter.rest.assertion.GenericAssertions.LoggedIn;

@Path("/users")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Users")
@SecurityRequirement(name = "api_key")
public class UsersResource extends AbstractResourceServerResource {

  private static final Logger log = LoggerFactory.getLogger(UsersResource.class);

  public UsersResource(CedarConfig cedarConfig) {
    super(cedarConfig);
  }

  public record UserDisplayName(@JsonProperty("@id") String id, @JsonProperty("schema:name") String name) {}

  @GET
  @Timed
  @Path("/{uuid}/display-name")
  @Operation(summary = "Display name for one user", description = "Returns only @id and schema:name.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", content = @Content(schema = @Schema(implementation = UserDisplayName.class)),
          description = "User identifier and display name"),
      @ApiResponse(responseCode = "204", description = "No display name available"),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Invalid user UUID"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)),
          description = "Unauthorized")
  })
  public Response displayName(@PathParam(PP_UUID) String uuid) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);
    if (!uuid.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
      return CedarResponse.badRequest().errorKey(CedarErrorKey.INVALID_DATA).message("Invalid user UUID").build();
    }
    String id = cedarConfig.getLinkedDataUtil().getUserId(uuid);
    FolderServerUser user = dataServices.getUserServiceSession(c).getUser(CedarUserId.build(id));
    if (user == null || !id.equals(user.getId())) {
      return Response.noContent().build();
    }
    String name = displayNameOf(user);
    return name.isEmpty() ? Response.noContent().build()
        : Response.ok(new UserDisplayName(id, name)).build();
  }

  static String displayNameOf(FolderServerUser user) {
    String name = user.getName();
    if (name == null || name.isBlank()) {
      name = Objects.toString(user.getFirstName(), "").strip() + " " + Objects.toString(user.getLastName(), "").strip();
    }
    return name.strip();
  }

  @GET
  @Timed
  @Operation(summary = "Users", description = "The Users endpoint returns one page of users, ordered by "
      + "identifier. With q it returns one page of the users whose name contains that text, ordered by name. "
      + "Where matching users have the same name, each carries an email address to tell them apart. No other user does.")
  @ApiResponses({
      @ApiResponse(responseCode = "200", description = "One page of users, ordered by identifier, or by name when q is given",
          content = @Content(schema = @Schema(implementation = UserListResponse.class))),
      @ApiResponse(responseCode = "400", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Bad request"),
      @ApiResponse(responseCode = "401", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Unauthorized"),
      @ApiResponse(responseCode = "403", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Forbidden"),
      @ApiResponse(responseCode = "404", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Not found"),
      @ApiResponse(responseCode = "500", content = @Content(schema = @Schema(implementation = CedarError.class)), description = "Internal server error")
  })
  public Response findUsers(
      @Parameter(description = "Text to find in the user's name without regard to case or accents. A name that holds the "
          + "words of the text in another order is found too. The name is the display "
          + "name, or the first and last name separated by a space. Absent or blank, every user is listed")
      @QueryParam(QP_Q) Optional<String> q,
      @Parameter(description = "Page size, from 1 to 500; defaults to 100",
          schema = @Schema(type = "integer", minimum = "1", maximum = "500", defaultValue = "100"))
      @QueryParam(QP_LIMIT) Optional<Integer> limit,
      @Parameter(description = "Rows to skip; defaults to 0",
          schema = @Schema(type = "integer", minimum = "0", defaultValue = "0"))
      @QueryParam(QP_OFFSET) Optional<Integer> offset) throws CedarException {
    CedarRequestContext c = buildRequestContext();
    c.must(c.user()).be(LoggedIn);

    UserServiceSession userSession = dataServices.getUserServiceSession(c);

    PagedQuery page = new PagedQuery(100, 500).limit(limit).offset(offset)
        .queryParameters(uriInfo.getQueryParameters());
    page.validate();
    String text = q.orElse("");
    ResourcePage<FolderServerUser> users = text.isBlank()
        ? userSession.findUsers(page.getLimit(), page.getOffset())
        : userSession.findUsersByName(text, page.getLimit(), page.getOffset());
    FolderServerUserListResponse rows = new FolderServerUserListResponse();
    rows.setUsers(users.resources());
    UserPage result = new UserPage(rows, uriInfo.getRequestUri().toString(), users.totalCount(),
        page.getLimit(), page.getOffset());
    return Response.ok(result).build();
  }
  public static final class UserPage extends PagedListResponse {
    private final FolderServerUserListResponse rows;

    UserPage(FolderServerUserListResponse rows, String url, long total, int limit, int offset) {
      this.rows = rows;
      page(url, total, limit, offset, false);
    }

    public List<org.metadatacenter.model.folderserver.extract.FolderServerUserExtract> getUsers() {
      return rows.getUsers();
    }
  }

}
