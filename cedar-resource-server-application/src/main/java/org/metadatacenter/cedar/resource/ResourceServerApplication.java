package org.metadatacenter.cedar.resource;

import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import io.dropwizard.lifecycle.Managed;
import org.metadatacenter.cedar.resource.resources.*;
import org.metadatacenter.cedar.resource.deletion.ArtifactDeletionCompletionService;
import org.metadatacenter.cedar.resource.restore.ArtifactRestoreCompletionService;
import org.metadatacenter.cedar.resource.search.IndexCreator;
import org.metadatacenter.cedar.resource.search.IndexJobGuard;
import org.metadatacenter.server.search.util.IndexRebuildRegistry;
import org.metadatacenter.server.search.util.RedisIndexRebuildStore;
import org.metadatacenter.cedar.util.dw.CedarDependencyHealthCheck;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceIndexResource;
import org.metadatacenter.cedar.util.dw.CedarMicroserviceApplication;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.model.ServerName;
import org.metadatacenter.server.cache.user.UserSummaryCache;
import org.metadatacenter.server.resource.CloneInstancesEnqueueService;
import org.metadatacenter.server.search.elasticsearch.service.NodeIndexingService;
import org.metadatacenter.server.search.elasticsearch.service.NodeSearchingService;
import org.metadatacenter.server.search.permission.SearchPermissionEnqueueService;
import org.metadatacenter.server.search.util.IndexUtils;
import org.jspecify.annotations.Nullable;

public class ResourceServerApplication extends CedarMicroserviceApplication<ResourceServerConfiguration> {

  /** The services that run in the background, built in initializeApp and started with the server. */
  private @Nullable Managed backgroundServices;

  public static void main(String[] args) throws Exception {
    new ResourceServerApplication().run(args);
  }

  @Override
  protected ServerName getServerName() {
    return ServerName.RESOURCE;
  }

  @Override
  protected void initializeWithBootstrap(Bootstrap<ResourceServerConfiguration> bootstrap, CedarConfig cedarConfig) {
  }

  @Override
  public void initializeApp() {
    UserSummaryCache.init(cedarConfig, userService);

    IndexUtils indexUtils = new IndexUtils(cedarConfig);
    NodeIndexingService nodeIndexingService = indexUtils.getNodeIndexingService();
    NodeSearchingService nodeSearchingService = indexUtils.getNodeSearchingService();

    SearchPermissionEnqueueService searchPermissionEnqueueService = new SearchPermissionEnqueueService(cedarConfig);

    CloneInstancesEnqueueService cloneInstanceEnqueueService = new CloneInstancesEnqueueService(cedarConfig);

    ArtifactDeletionCompletionService artifactDeletionCompletionService = new ArtifactDeletionCompletionService(
        cedarConfig, userService, nodeIndexingService);
    ArtifactRestoreCompletionService artifactRestoreCompletionService = new ArtifactRestoreCompletionService(cedarConfig, userService);
    org.metadatacenter.server.resource.ArtifactCreateCleanupService artifactCreateCleanupService =
        new org.metadatacenter.server.resource.ArtifactCreateCleanupService(cedarConfig, userService);
    AbstractResourceServerResource.injectArtifactCreateCleanupService(artifactCreateCleanupService);
    org.metadatacenter.cedar.resource.version.VersionProjectionService versionProjectionService =
        new org.metadatacenter.cedar.resource.version.VersionProjectionService(cedarConfig, userService, nodeIndexingService);
    AbstractResourceServerResource.injectVersionProjectionService(versionProjectionService);

    CommandGenericResource.injectUserService(userService);
    CommandSearchResource.injectUserService(userService);
    SearchResource.injectServices(nodeIndexingService, nodeSearchingService,
        searchPermissionEnqueueService);
    AbstractResourceServerResource.injectArtifactDeletionCompletionService(artifactDeletionCompletionService);
    AbstractResourceServerResource.injectArtifactRestoreCompletionService(artifactRestoreCompletionService);
    backgroundServices = new Managed() {
      @Override
      public void start() {
        searchPermissionEnqueueService.start();
        artifactDeletionCompletionService.start();
        artifactRestoreCompletionService.start();
        artifactCreateCleanupService.start();
        versionProjectionService.start();
      }

      @Override
      public void stop() {
        versionProjectionService.close();
        artifactCreateCleanupService.close();
        artifactRestoreCompletionService.close();
        artifactDeletionCompletionService.close();
        searchPermissionEnqueueService.close();
      }
    };

    CommandVersionResource.injectCloneInstancesEnqueueServices(cloneInstanceEnqueueService);

    // Both this server and the worker write to the search index, so the record of a rebuild in
    // progress has to be visible to both or the worker mirrors nothing into it.
    IndexRebuildRegistry.install(new RedisIndexRebuildStore(cedarConfig.getCacheConfig().getPersistent()));

    // Must follow the install above: it reads the record through the store.
    IndexJobGuard.recoverFromStore();

    IndexCreator.ensureSearchIndexExists(cedarConfig);
  }

  @Override
  public void runApp(ResourceServerConfiguration configuration, Environment environment) {
    Managed services = backgroundServices;
    if (services == null)
      throw new IllegalStateException("The background services are built in initializeApp, which runs first");
    environment.lifecycle().manage(services);

    final CedarMicroserviceIndexResource index =
        new CedarMicroserviceIndexResource(cedarConfig, getServerName());
    environment.jersey().register(new org.metadatacenter.cedar.util.dw.ArtifactReadFormatFilter());
    environment.jersey().register(index);
    environment.jersey().register(new ArtifactCountsResource(cedarConfig));

    final FoldersResource folders = new FoldersResource(cedarConfig);
    environment.jersey().register(folders);
    environment.jersey().register(new org.metadatacenter.cedar.resource.resources.RecursiveFolderResource(cedarConfig));

    final FolderContentsResource folderContents = new FolderContentsResource(cedarConfig);
    environment.jersey().register(folderContents);

    final UsersResource user = new UsersResource(cedarConfig);
    environment.jersey().register(user);

    final CommandGenericResource commandGeneric = new CommandGenericResource(cedarConfig);
    environment.jersey().register(commandGeneric);

    final CommandFileSystemResource commandFileSystem = new CommandFileSystemResource(cedarConfig);
    environment.jersey().register(commandFileSystem);


    final CommandVersionResource commandVersion = new CommandVersionResource(cedarConfig);
    environment.jersey().register(commandVersion);

    final CommandSearchResource commandSearch = new CommandSearchResource(cedarConfig);
    environment.jersey().register(commandSearch);
    environment.jersey().register(new JobsResource(cedarConfig));

    final CommandCategoriesResource commandCategories = new CommandCategoriesResource(cedarConfig);
    environment.jersey().register(commandCategories);

    final CommandInclusionSubgraphResource commandInclusionSubgraph = new CommandInclusionSubgraphResource(cedarConfig);
    environment.jersey().register(commandInclusionSubgraph);

    final SearchResource search = new SearchResource(cedarConfig);
    environment.jersey().register(search);

    final SearchDeepResource searchDeep = new SearchDeepResource(cedarConfig);
    environment.jersey().register(searchDeep);

    final TemplateFieldsResource fields = new TemplateFieldsResource(cedarConfig);
    environment.jersey().register(fields);

    final TemplateElementsResource elements = new TemplateElementsResource(cedarConfig);
    environment.jersey().register(elements);

    environment.jersey().register(new OpenArtifactsResource(cedarConfig));

    final TemplatesResource templates = new TemplatesResource(cedarConfig);
    environment.jersey().register(templates);

    final TemplateInstancesResource instances = new TemplateInstancesResource(cedarConfig);
    environment.jersey().register(instances);

    environment.jersey().register(new org.metadatacenter.cedar.resource.resources.ValueConstraintsResource(cedarConfig));

    final CategoriesResource categories = new CategoriesResource(cedarConfig);
    environment.jersey().register(categories);

    // Search and folder listing are the bulk of what this server answers, and both read the
    // OpenSearch index. Redis is not gated here: the search-permission events it carries go to a
    // Neo4j outbox first and a managed relay drains it, so an outage delays reindexing rather than
    // stopping the server.
    environment.healthChecks().register("opensearch", CedarDependencyHealthCheck.gating(
        "OpenSearch", new IndexUtils(cedarConfig).getEsManagementService()::verifyConnectivity));
  }
}
