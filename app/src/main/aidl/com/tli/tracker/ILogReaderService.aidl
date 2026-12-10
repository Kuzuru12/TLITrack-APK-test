package com.tli.tracker;

interface ILogReaderService {
    String[] readNewLogLines(String filePath, long lastOffset);
    String findLogFilePath();
    void destroy();
}
