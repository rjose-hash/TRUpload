
package com.trupload.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "trupload.rte")
public class RteProperties {

    private String remoteServer;
    private String remoteExecutablePath;
    private String outputDirectory;
    private String fileExtension;
    private String powerShellExecutable;

    private String remoteUsername;
    private String remotePassword;

    private String logDirectory = "D:/TRUpload/Logs/RTE";

    private int connectionTimeoutSeconds;
    private int executionTimeoutSeconds;

    public String getRemoteServer() {
        return remoteServer;
    }

    public void setRemoteServer(String remoteServer) {
        this.remoteServer = remoteServer;
    }

    public String getRemoteExecutablePath() {
        return remoteExecutablePath;
    }

    public void setRemoteExecutablePath(String remoteExecutablePath) {
        this.remoteExecutablePath = remoteExecutablePath;
    }

    public String getOutputDirectory() {
        return outputDirectory;
    }

    public void setOutputDirectory(String outputDirectory) {
        this.outputDirectory = outputDirectory;
    }

    public String getFileExtension() {
        return fileExtension;
    }

    public void setFileExtension(String fileExtension) {
        this.fileExtension = fileExtension;
    }

    public String getPowerShellExecutable() {
        return powerShellExecutable;
    }

    public void setPowerShellExecutable(String powerShellExecutable) {
        this.powerShellExecutable = powerShellExecutable;
    }

    public String getRemoteUsername() {
        return remoteUsername;
    }

    public void setRemoteUsername(String remoteUsername) {
        this.remoteUsername = remoteUsername;
    }

    public String getRemotePassword() {
        return remotePassword;
    }

    public void setRemotePassword(String remotePassword) {
        this.remotePassword = remotePassword;
    }

    public String getLogDirectory() {
        return logDirectory;
    }

    public void setLogDirectory(String logDirectory) {
        this.logDirectory = logDirectory;
    }

    public int getConnectionTimeoutSeconds() {
        return connectionTimeoutSeconds;
    }

    public void setConnectionTimeoutSeconds(int connectionTimeoutSeconds) {
        this.connectionTimeoutSeconds = connectionTimeoutSeconds;
    }

    public int getExecutionTimeoutSeconds() {
        return executionTimeoutSeconds;
    }

    public void setExecutionTimeoutSeconds(int executionTimeoutSeconds) {
        this.executionTimeoutSeconds = executionTimeoutSeconds;
    }
}
