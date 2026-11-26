package top.keiskei.superagent.sdk.core;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** Host-enforced OS/container launcher that must confine the entire process tree before exec. */
@FunctionalInterface
public interface McpProcessSandbox {
    Process start(Launch launch) throws IOException;

    record Launch(String serverId, Path executable, Path workingDirectory, List<String> arguments,
                  Map<String, String> environment, List<Path> readableRoots, List<Path> writableRoots,
                  SdkConfig.NetworkConfig network, String trust, String source, String packageName,
                  String packageVersion, String packageDigest, Path packagePath, String executableSha256) {
        public Launch {
            arguments = List.copyOf(arguments);
            environment = Map.copyOf(environment);
            readableRoots = List.copyOf(readableRoots);
            writableRoots = List.copyOf(writableRoots);
            network = copy(network);
        }

        private static SdkConfig.NetworkConfig copy(SdkConfig.NetworkConfig source) {
            SdkConfig.NetworkConfig copy = new SdkConfig.NetworkConfig();
            copy.setAllowHosts(source.getAllowHosts());
            copy.setAllowCidrs(source.getAllowCidrs());
            copy.setAllowedPorts(source.getAllowedPorts());
            copy.setDenyPrivateNetworks(source.isDenyPrivateNetworks());
            copy.setAllowHttp(source.isAllowHttp());
            copy.setRedirects(source.getRedirects());
            return copy;
        }
    }
}
