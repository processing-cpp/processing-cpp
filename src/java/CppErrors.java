package processing.mode.cpp;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Numbered compiler errors. Each entry turns a g++ message into a code and a
 * plain explanation; the code has a page at processing-cpp.github.io/error/.
 * Patterns are deliberately narrow: no code is better than a wrong code.
 * g++ quotes names with typographic quotes (or ' in the C locale), so the
 * patterns use "." where a quote appears.
 */
final class CppErrors {
  static final String BASE = "https://processing-cpp.github.io/error/";

  record Hit(String code, String message) {
    String url()  { return BASE + code + ".html"; }
    /** Common mistakes explained in words have no number and no page. */
    boolean hasPage() { return !code.isEmpty(); }
    String text() { return hasPage() ? code + ": " + message : message; }
  }

  private record Rule(String code, Pattern pattern, String message) {}

  private static Rule rule(String code, String regex, String message) {
    return new Rule(code, Pattern.compile(regex), message);
  }

  private static final String NS = "(?:Processing::)?";

  // $1 in a message is replaced by the pattern's first group
  private static final Rule[] RULES = {
    // E0001..E0003: types that own a graphics resource can't be copied
    rule("PTR", "use of deleted function .*\\b(PGraphics|PImage|PShader)\\b", ""),
    // E0008: event/lifecycle function with the wrong parameters, so "override" has nothing to override
    rule("EVT", "(?:\\w+::)*(setup|draw|settings|mouse(?:Pressed|Released|Clicked|Moved|Dragged|Wheel|Entered|Exited)|key(?:Pressed|Released|Typed))\\(([^)]*)\\). marked .override., but does not override", ""),
    rule("PTR", "conversion from ." + NS + "(PGraphics|PImage|PShader)\\*. to non-scalar type", ""),
    rule("PTR", "cannot convert ." + NS + "(PGraphics|PImage|PShader). to ." + NS + "\\1\\*.", ""),
    rule("E0004", "structured binding declaration cannot have type", 
         "Java-style array declarations aren't supported. Write int a[] = {...} or use a list type"),
    rule("E0004", "expected unqualified-id before .\\[. token",
         "Java-style array declarations aren't supported. Write int a[] = {...} or use a list type"),
    rule("E0005", "request for member .* in .*::get\\(.*which is of pointer type",
         "ArrayList.get() returns a pointer, not a value. Use -> instead of ."),
    rule("E0006", "expected primary-expression before .\\.. token",
         "Java static access (Type.member) is not valid in C++. Use Type::member"),
    rule("E0007", "changes meaning of ." + NS + "(\\w+).",
         "Variable name shadows the Processing type $1. Pick a different name"),
  };

  // ── Common mistakes without a numbered page ───────────────────────────────

  private static final String NAME = "([A-Za-z_]\\w*)";

  /** Words Java has and C++ doesn't, and what to write instead. */
  private static final java.util.Map<String, String> JAVA_WORDS = java.util.Map.of(
      "extends", "C++ has no extends. Write class B : public A instead of class B extends A",
      "implements", "C++ has no implements. Write class B : public A instead of class B implements A",
      "interface", "C++ has no interface. Write a class with functions like virtual void show() = 0;",
      "abstract", "C++ has no abstract. Mark the function instead: virtual void show() = 0;",
      "import", "C++ has no import. Write #include <name>, without a semicolon",
      "instanceof", "C++ has no instanceof. Write dynamic_cast<Type*>(object) != nullptr",
      "super", "C++ has no super. Call the base class by its name, like Base::show()",
      "var", "C++ has no var. Write auto x = ... instead");

  private static final Pattern[] PLAIN = {
      /* 0 */ Pattern.compile("expected (?:'\\S+' or )*';'"),
      /* 1 */ Pattern.compile("'" + NAME + "' (?:was not declared in this scope|does not name a type|has not been declared)(?:.*did you mean '([^']+)')?"),
      /* 2 */ Pattern.compile("request for member '([^']+)' in '(.+?)', which is of pointer type"),
      /* 3 */ Pattern.compile("base operand of '->' has non-pointer type"),
      /* 4 */ Pattern.compile("(?:could not convert .*\\bfrom|conversion from|cannot convert) '" + NS + "([^']+)\\*' to (?:non-scalar type )?'" + NS + "\\1'"),
      /* 5 */ Pattern.compile("expected '\\}' at end of input|expected '\\}' before end of"),
      /* 6 */ Pattern.compile("expected (?:unqualified-id|declaration) before '\\}' token"),
      /* 7 */ Pattern.compile("invalid types '.*\\[(?:float|double)\\]' for array subscript"),
      /* 8 */ Pattern.compile("no matching function for call to '(?:\\w+::)*" + NAME + "\\((.*)\\)'"),
      /* 9 */ Pattern.compile("too (few|many) arguments to function '[^']*?(?:\\w+::)*" + NAME + "\\("),
      /* 10 */ Pattern.compile("expected '\\)' before"),
      /* 11 */ Pattern.compile("missing terminating (\\S) character"),
      /* 12 */ Pattern.compile("invalid conversion from 'const char\\*' to '([^']+)'"),
      /* 13 */ Pattern.compile("conversion from '[^']*nullptr_t'.* to non-scalar type '([^']+)'"),
  };

  /** A plain explanation of a common mistake, or null. */
  private static Hit explain(String gccMessage) {
    String msg = CppBuild.rewriteGccError(plainQuotes(gccMessage));
    for (int i = 0; i < PLAIN.length; i++) {
      Matcher m = PLAIN[i].matcher(msg);
      if (!m.find()) continue;
      String text = switch (i) {
        case 0 -> "Missing a semicolon ;";
        case 1 -> {
          String word = JAVA_WORDS.get(m.group(1));
          if (word != null) yield word;
          String what = msg.contains("does not name a type")
              ? m.group(1) + " isn't a type C++ knows. Check the spelling"
              : m.group(1) + " isn't defined here. Check the spelling, or declare it first";
          yield m.group(2) == null ? what : what + ". Did you mean " + m.group(2) + "?";
        }
        case 2 -> {
          Matcher name = Pattern.compile("(?:^|->|\\)|\\.)" + NAME + "$").matcher(m.group(2));
          String v = name.find() ? name.group(1) : null;
          yield v == null
              ? "This is a pointer. Write ->" + m.group(1) + " instead of ." + m.group(1)
              : v + " is a pointer. Write " + v + "->" + m.group(1) + " instead of " + v + "." + m.group(1);
        }
        case 3 -> "This isn't a pointer. Write . instead of ->";
        case 4 -> m.group(1).matches("(?:ArrayList|HashMap|IntList|FloatList|StringList|IntDict|FloatDict|StringDict)\\b.*")
            ? "Leave out new. Write " + m.group(1) + " name;"
            : "new " + m.group(1) + "(...) gives a pointer. Write " + m.group(1) + "* name = new "
            + m.group(1) + "(...), or leave out new";
        case 5 -> "Missing a closing brace }";
        case 6 -> "There is one closing brace } too many";
        case 7 -> "A position in an array must be a whole number. Write int(...) around it";
        case 8 -> m.group(1) + "() can't be called with (" + m.group(2) + "). Check how many values it takes and their types";
        case 9 -> m.group(2) + "() was called with too " + m.group(1) + " values";
        case 10 -> "Missing a closing parenthesis )";
        case 11 -> "Missing a closing quote " + m.group(1);
        case 12 -> "Text in quotes can't be used as " + (m.group(1).startsWith("i") ? "an " : "a ") + m.group(1);
        default -> m.group(1) + " can't be null. Use a pointer, " + m.group(1) + "*, instead";
      };
      return new Hit("", text);
    }
    return null;
  }

  /** A mistake found by reading the sketch, once g++ has refused it. */
  record Spot(int line, Hit hit) {}

  /** The bracket that is never closed, or closed once too often. g++ often only notices far away. */
  static Spot brackets(String source) {
    java.util.ArrayDeque<Object[]> open = new java.util.ArrayDeque<>();   // {bracket, line}
    int line = 1;
    for (CppLexer.Token t : CppLexer.tokenize(source)) {
      String s = t.text();
      if (t.kind() == CppLexer.Kind.PUNCT) {
        if (s.equals("{") || s.equals("(") || s.equals("[")) open.push(new Object[]{s, line});
        else if (s.equals("}") || s.equals(")") || s.equals("]")) {
          if (open.isEmpty()) return new Spot(line, new Hit("", "There is one closing " + s + " too many"));
          String want = open.peek()[0].equals("{") ? "}" : open.peek()[0].equals("(") ? ")" : "]";
          if (!s.equals(want)) return new Spot((int) open.peek()[1], new Hit("", "This line opens a " + open.peek()[0] + " that is never closed"));
          open.pop();
        }
      }
      for (int i = 0; i < s.length(); i++) if (s.charAt(i) == '\n') line++;
    }
    return open.isEmpty() ? null : new Spot((int) open.peek()[1], new Hit("", "This line opens a " + open.peek()[0] + " that is never closed"));
  }

  /** What to tell the user about a failed build, and the line in the joined tabs (or -1). */
  static Spot diagnose(String source, String gccOutput) {
    Hit first = null;
    int line = -1;
    boolean seen = false;
    for (String l : gccOutput.split("\n")) {
      if (!l.contains("error:")) continue;
      Matcher at = Pattern.compile("sketch\\.pde:(\\d+):").matcher(l);
      int n = at.find() ? semicolonLine(source, Integer.parseInt(at.group(1)), l) : -1;
      if (!seen) { first = match(l); line = n; seen = true; }
      // a Java word C++ doesn't have is the cause, wherever g++ stumbles first
      Matcher word = Pattern.compile("'(extends|implements|interface|abstract|import|instanceof)'").matcher(plainQuotes(l));
      if (word.find()) return new Spot(n, new Hit("", JAVA_WORDS.get(word.group(1))));
    }
    if (first != null && first.hasPage()) return new Spot(line, first);
    if (!gccOutput.contains("missing terminating")) {
      Spot b = brackets(source);
      if (b != null) return b;
    }
    if (first == null) first = find(gccOutput);   // a later error we know says more than nothing
    return new Spot(line, first);
  }

  static String plainQuotes(String s) {
    return s.replace('\u2018', '\'').replace('\u2019', '\'');
  }

  /**
   * g++ reports a missing semicolon at the next word, often on a later line.
   * Returns the 1-based line where the semicolon belongs, or the same line.
   */
  static int semicolonLine(String source, int line, String gccMessage) {
    Matcher m = Pattern.compile("expected (?:'\\S+' or )*';' before (?:'([^']+)'|(\\w+ constant))").matcher(plainQuotes(gccMessage));
    if (!m.find() || source == null) return line;
    java.util.List<CppLexer.Token> toks = CppLexer.tokenize(source);
    int at = 1, last = -1;
    for (CppLexer.Token t : toks) {
      if (t.significant()) {
        if (at == line) {     // the first word on the reported line
          boolean isNext = m.group(1) == null || t.text().startsWith(m.group(1)) || m.group(1).startsWith(t.text());
          return isNext && last > 0 ? last : line;
        }
        if (at > line) return line;
      }
      for (int i = 0; i < t.text().length(); i++) if (t.text().charAt(i) == '\n') at++;
      if (t.significant()) last = at;
    }
    return line;
  }

  /** The code for one g++ message, or null when it isn't one we know. */
  static Hit match(String gccMessage) {
    if (gccMessage == null) return null;
    for (Rule r : RULES) {
      Matcher m = r.pattern().matcher(gccMessage);
      if (!m.find()) continue;
      if (r.code().equals("EVT")) {
        String fn = m.group(1), got = m.group(2).trim();
        String want = fn.equals("mouseWheel") ? "mouseWheel(MouseEvent e)"
            : fn.startsWith("mouse") ? fn + "() or " + fn + "(MouseEvent e)"
            : fn.startsWith("key") ? fn + "() or " + fn + "(KeyEvent e)"
            : fn + "()";
        return new Hit("E0008", fn + "(" + got + ") has the wrong parameters, so Processing never calls it. Write " + want);
      }
      if (r.code().equals("PTR")) {
        String t = m.group(1);
        String code = t.equals("PGraphics") ? "E0001" : t.equals("PImage") ? "E0002" : "E0003";
        return new Hit(code, t + " needs to be a pointer. Use " + t + "* instead of " + t);
      }
      String msg = r.message();
      if (msg.contains("$1") && m.groupCount() >= 1) msg = msg.replace("$1", m.group(1));
      return new Hit(r.code(), msg);
    }
    return explain(gccMessage);
  }

  /** First known error in a whole g++ output, or null. */
  static Hit find(String gccOutput) {
    if (gccOutput == null) return null;
    for (String line : gccOutput.split("\n")) {
      if (!line.contains("error:")) continue;
      Hit h = match(line);
      if (h != null) return h;
    }
    return null;
  }

  /** Text for a linter squiggle: the coded text when known, else the fallback. */
  static String describe(String rawGccMessage, String fallback) {
    Hit h = match(rawGccMessage);
    return h == null ? fallback : h.hasPage() ? h.text() + "  (" + h.url() + ")" : h.text();
  }

  private CppErrors() {}
}
