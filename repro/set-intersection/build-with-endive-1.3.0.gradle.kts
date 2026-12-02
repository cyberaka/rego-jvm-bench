// Override run.endive to 1.3.0 for the repro.
configurations.all {
    resolutionStrategy.eachDependency {
        if (requested.group == "run.endive") {
            useVersion("1.3.0")
            because("Testing Endive 1.3.0 fix for the decision-aggregation bug.")
        }
    }
}
