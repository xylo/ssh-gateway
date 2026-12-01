package de.endrullis.sshgateway.security;

import lombok.val;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Heuristic flagging of suspicious commands. Not a security boundary – only a hint in the approval dialog.
 */
public final class RiskAnalyzer {
	private record Rule(Pattern pattern, String label) {
	}

	private final List<Rule> rules = new ArrayList<>();
	private final List<String> pathHints;

	public RiskAnalyzer(List<String> extraPatterns, List<String> pathHints) {
		this.pathHints = pathHints;
		add("\\bsudo\\b", "sudo (elevated privileges)");
		add("\\brm\\s+(-[a-zA-Z]*[rf]|--recursive|--force)", "rm with -r/-f (deletion)");
		add("(curl|wget)[^|;&]*\\|\\s*(sudo\\s+)?(sh|bash|zsh)\\b", "Download piped directly to shell");
		add("\\|\\s*(sudo\\s+)?(sh|bash|zsh)\\b", "Output piped to shell");
		add("\\b(dd|mkfs\\S*|fdisk|parted|shred|wipefs)\\b", "Disk operation");
		add("\\b(shutdown|reboot|halt|poweroff)\\b|\\binit\\s+[06]\\b", "Shutdown/Reboot");
		add("\\b(chmod|chown)\\s+(-\\w*R|--recursive)", "Recursive permission change");
		add(">{1,2}\\s*(?!&|/dev/null)\\S", "Writes to file via redirection");
		add("\\b(eval|base64\\s+-d|xargs)\\b", "eval/base64 -d/xargs (obfuscation possible)");
		add("\\b(nc|ncat|netcat|socat)\\b", "Network tool (nc/socat)");
		add("\\b(scp|rsync|sftp|ssh)\\b", "Additional network connection / file transfer");
		add("\\b(systemctl|service)\\s+(stop|disable|restart|mask)\\b", "Service stopped/restarted");
		add("\\b(iptables|nft|ufw|firewall-cmd)\\b", "Firewall modification");
		for (String e : extraPatterns) {
			rules.add(new Rule(Pattern.compile(e, Pattern.CASE_INSENSITIVE), "Custom rule: " + e));
		}
	}

	private void add(String regex, String label) {
		rules.add(new Rule(Pattern.compile(regex, Pattern.CASE_INSENSITIVE), label));
	}

	public List<String> analyze(String command) {
		List<String> flags = new ArrayList<>();
		for (Rule r : rules) if (r.pattern().matcher(command).find()) flags.add(r.label());
		for (String h : pathHints) if (command.contains(h)) flags.add(pathHintLabel(h));
		return flags;
	}

	/**
	 * A text range in the command that triggered a rule.
	 *
	 * @param start inclusive start index
	 * @param end   exclusive end index
	 * @param label the label of the triggering rule
	 */
	public record Match(int start, int end, String label) {
	}

	/**
	 * Finds all text ranges in the command that trigger a rule, e.g. for highlighting in the approval dialog.
	 */
	public List<Match> findMatches(String command) {
		List<Match> matches = new ArrayList<>();
		for (Rule r : rules) {
			val m = r.pattern().matcher(command);
			while (m.find()) {
				if (m.end() > m.start()) {
					matches.add(new Match(m.start(), m.end(), r.label()));
				}
			}
		}
		for (String h : pathHints) {
			if (h.isEmpty()) continue;
			for (int i = command.indexOf(h); i >= 0; i = command.indexOf(h, i + 1)) {
				matches.add(new Match(i, i + h.length(), pathHintLabel(h)));
			}
		}
		return matches;
	}

	private static String pathHintLabel(String hint) {
		return "May reference a denied path: " + hint;
	}
}
