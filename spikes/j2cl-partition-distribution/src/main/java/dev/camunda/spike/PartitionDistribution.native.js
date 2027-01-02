// Spliced into the generated module of dev.camunda.spike.PartitionDistribution by J2CL.
// Under ADVANCED_OPTIMIZATIONS Closure renames and prunes everything that is not reachable from an
// entry point, so the public JS API is installed explicitly with quoted (never renamed) keys.
// Deferred because in BUNDLE mode the class' dependencies are not resolved yet at this point.
setTimeout(function() {
  var api = {
    'distribute': function(partitionCount, replicationFactor, clusterSize, zones, zonedMembers) {
      return PartitionDistribution.distribute(
          partitionCount, replicationFactor, clusterSize, zones, zonedMembers);
    },
    'members': function(clusterSize, zones, zonedMembers) {
      return PartitionDistribution.members(clusterSize, zones, zonedMembers);
    }
  };
  var root = typeof globalThis !== 'undefined' ? globalThis : window;
  root['zeebe'] = root['zeebe'] || {};
  root['zeebe']['PartitionDistribution'] = api;
}, 0);
