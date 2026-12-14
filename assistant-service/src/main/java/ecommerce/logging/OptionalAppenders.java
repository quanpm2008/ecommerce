package ecommerce.logging;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.rolling.RollingFileAppender;
import net.logstash.logback.appender.LogstashTcpSocketAppender;

/**
 * The two optional log destinations of logback-spring.xml. Each starts only when its environment variable is set, so
 * an unconfigured service logs to the console alone and never tries to open a file or connect anywhere.
 */
public final class OptionalAppenders {

	private OptionalAppenders() {
	}

	/** JSON lines in {@code <dir>/<service>.log}; disabled while {@code dir} is empty. */
	public static class File extends RollingFileAppender<ILoggingEvent> {

		private String dir = "";

		private String service = "service";

		public void setDir(String dir) {
			this.dir = dir == null ? "" : dir.trim();
			applyFile();
		}

		public void setService(String service) {
			this.service = service;
			applyFile();
		}

		/** Logback wants the file set before the rolling policy, so it is set here rather than in start(). */
		private void applyFile() {
			if (!dir.isEmpty()) {
				setFile(dir + "/" + service + ".log");
			}
		}

		@Override
		public void start() {
			if (dir.isEmpty()) {
				addInfo("LOG_FILE_DIR is not set: file logging is off");
				return;
			}
			super.start();
		}

		@Override
		public void doAppend(ILoggingEvent event) {
			if (isStarted()) {
				super.doAppend(event);
			}
		}

	}

	/** JSON lines pushed to {@code host:port} over TCP; disabled while {@code target} is empty. */
	public static class Tcp extends LogstashTcpSocketAppender {

		private boolean enabled;

		public void setTarget(String target) {
			if (target != null && !target.isBlank()) {
				addDestination(target.trim());
				enabled = true;
			}
		}

		@Override
		public void start() {
			if (!enabled) {
				addInfo("LOG_TCP_DESTINATION is not set: log push is off");
				return;
			}
			super.start();
		}

		@Override
		public void doAppend(ILoggingEvent event) {
			if (isStarted()) {
				super.doAppend(event);
			}
		}

	}

}
