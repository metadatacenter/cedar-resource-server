package org.metadatacenter.cedar.resource.resources.swaggermodel;

import io.swagger.v3.oas.annotations.media.Schema;
import org.jspecify.annotations.Nullable;

/**
 * Documentation-only model for a CEDAR user.
 *
 * <p>CEDAR user resources are proxied as raw JSON with no fixed Java type on the wire, so this
 * thin bean exists purely to reproduce the {@code User} schema that the hand-authored spec
 * exposed. Properties whose JSON names are not legal Java identifiers (e.g. {@code @id}, {@code schema:name}) are
 * mapped via the {@code name} attribute of {@link Schema}.</p>
 */
@Schema(name = "User", description = "A CEDAR user as the users listing shows it.")
public class User {

  @Schema(name = "@id", description = "Unique URL identifier representing a specific user.")
  private @Nullable String id;

  @Schema(name = "firstName", description = "First name.")
  private @Nullable String firstName;

  @Schema(name = "lastName", description = "Last name.")
  private @Nullable String lastName;

  @Schema(name = "email", description = "Email address. Present only in a search by name, for a user whose display "
      + "name another match has too.")
  private @Nullable String email;

  @Schema(name = "pav:createdOn", format = "date-time", description = "Creation time in xsd:dateTime format.")
  private @Nullable String createdOn;

  @Schema(name = "createdOnTS", description = "Creation time as Unix timestamp.")
  private @Nullable Long createdOnTS;

  @Schema(name = "pav:lastUpdatedOn", format = "date-time", description = "Last update time in xsd:dateTime format.")
  private @Nullable String lastUpdatedOn;

  @Schema(name = "lastUpdatedOnTS", description = "Last update time as Unix timestamp.")
  private @Nullable Long lastUpdatedOnTS;

  @Schema(name = "sourceHash", description = "Reserved for further use. Currently null.", nullable = true)
  private @Nullable String sourceHash;

  @Schema(name = "schema:identifier", description = "Reserved for further use. Currently null.", nullable = true)
  private @Nullable String identifier;

  @Schema(name = "schema:name", description = "Display name.")
  private @Nullable String name;

  @Schema(name = "schema:description", description = "Reserved for further use. Currently null.", nullable = true)
  private @Nullable String description;

  @Schema(name = "resourceType", description = "The value \"user\"")
  private @Nullable String resourceType;

  public @Nullable String getId() {
    return id;
  }

  public void setId(String id) {
    this.id = id;
  }

  public @Nullable String getFirstName() {
    return firstName;
  }

  public void setFirstName(String firstName) {
    this.firstName = firstName;
  }

  public @Nullable String getLastName() {
    return lastName;
  }

  public void setLastName(String lastName) {
    this.lastName = lastName;
  }

  public @Nullable String getEmail() {
    return email;
  }

  public void setEmail(String email) {
    this.email = email;
  }

  public @Nullable String getCreatedOn() {
    return createdOn;
  }

  public void setCreatedOn(String createdOn) {
    this.createdOn = createdOn;
  }

  public @Nullable Long getCreatedOnTS() {
    return createdOnTS;
  }

  public void setCreatedOnTS(Long createdOnTS) {
    this.createdOnTS = createdOnTS;
  }

  public @Nullable String getLastUpdatedOn() {
    return lastUpdatedOn;
  }

  public void setLastUpdatedOn(String lastUpdatedOn) {
    this.lastUpdatedOn = lastUpdatedOn;
  }

  public @Nullable Long getLastUpdatedOnTS() {
    return lastUpdatedOnTS;
  }

  public void setLastUpdatedOnTS(Long lastUpdatedOnTS) {
    this.lastUpdatedOnTS = lastUpdatedOnTS;
  }

  public @Nullable String getSourceHash() {
    return sourceHash;
  }

  public void setSourceHash(String sourceHash) {
    this.sourceHash = sourceHash;
  }

  public @Nullable String getIdentifier() {
    return identifier;
  }

  public void setIdentifier(String identifier) {
    this.identifier = identifier;
  }

  public @Nullable String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public @Nullable String getDescription() {
    return description;
  }

  public void setDescription(String description) {
    this.description = description;
  }

  public @Nullable String getResourceType() {
    return resourceType;
  }

  public void setResourceType(String resourceType) {
    this.resourceType = resourceType;
  }
}
