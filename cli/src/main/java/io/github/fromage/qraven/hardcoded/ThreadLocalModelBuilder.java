package io.github.fromage.qraven.hardcoded;

import org.apache.maven.model.Model;
import org.apache.maven.model.building.DefaultModelBuilderFactory;
import org.apache.maven.model.building.ModelBuilder;
import org.apache.maven.model.building.ModelBuildingException;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.model.building.ModelBuildingResult;
import org.apache.maven.model.building.Result;

import java.io.File;

/**
 * A {@link ModelBuilder} that gives every thread its own {@link org.apache.maven.model.building.DefaultModelBuilder}.
 * <p>
 * Aether's descriptor reader reads the poms of dependencies through one ModelBuilder that lives as long as the
 * repository system, and qraven resolves from many threads through that one repository system. The default model
 * validator of maven-model-builder keeps an unsynchronized {@code HashSet} of the ids it has validated, so sharing
 * it between threads corrupts that set (a {@code ClassCastException: HashMap$Node cannot be cast to
 * HashMap$TreeNode} once the set is large enough to treeify). A builder per thread keeps the resolution parallel and
 * lock-free; each thread just keeps its own copy of that cache, which is only an optimisation.
 */
final class ThreadLocalModelBuilder implements ModelBuilder {

    private final ThreadLocal<ModelBuilder> delegates =
            ThreadLocal.withInitial(() -> new DefaultModelBuilderFactory().newInstance());

    /** The builder used by the calling thread. */
    ModelBuilder delegate() {
        return delegates.get();
    }

    @Override
    public ModelBuildingResult build(ModelBuildingRequest request) throws ModelBuildingException {
        return delegate().build(request);
    }

    @Override
    public ModelBuildingResult build(ModelBuildingRequest request, ModelBuildingResult result)
            throws ModelBuildingException {
        return delegate().build(request, result);
    }

    @Override
    public Result<? extends Model> buildRawModel(File pomFile, int validationLevel, boolean locationTracking) {
        return delegate().buildRawModel(pomFile, validationLevel, locationTracking);
    }
}
