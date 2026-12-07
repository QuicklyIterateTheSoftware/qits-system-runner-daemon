package eu.wohlben.qits.systemrunner;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.jboss.logmanager.ExtLogRecord;

/** The formatted lines one class logs, from {@link #start} until {@link #close}. */
final class LogCapture implements AutoCloseable {

  private final Logger logger;
  private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
  private final Handler handler =
      new Handler() {
        @Override
        public void publish(LogRecord record) {
          lines.add(
              record.getLevel() + " "
                  + (record instanceof ExtLogRecord ext
                      ? ext.getFormattedMessage()
                      : String.valueOf(record.getMessage())));
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
      };

  private LogCapture(Class<?> type) {
    this.logger = Logger.getLogger(type.getName());
    logger.addHandler(handler);
  }

  static LogCapture start(Class<?> type) {
    return new LogCapture(type);
  }

  /** Every line so far, each {@code <LEVEL> <message>}. */
  List<String> lines() {
    synchronized (lines) {
      return List.copyOf(lines);
    }
  }

  @Override
  public void close() {
    logger.removeHandler(handler);
  }
}
