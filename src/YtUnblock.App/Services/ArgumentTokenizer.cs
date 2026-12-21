namespace YtUnblock.App.Services;

/// <summary>Splits a Windows command line into arguments, honouring double quotes.</summary>
public static class ArgumentTokenizer
{
    public static List<string> Split(string commandLine)
    {
        var result = new List<string>();
        var current = new System.Text.StringBuilder();
        var inQuotes = false;
        var hasToken = false;

        for (var i = 0; i < commandLine.Length; i++)
        {
            var c = commandLine[i];

            if (c == '\\')
            {
                var backslashes = 1;
                while (i + backslashes < commandLine.Length && commandLine[i + backslashes] == '\\')
                {
                    backslashes++;
                }

                if (i + backslashes < commandLine.Length && commandLine[i + backslashes] == '"')
                {
                    current.Append('\\', backslashes / 2);
                    if (backslashes % 2 == 1)
                    {
                        current.Append('"');
                        i += backslashes;
                    }
                    else
                    {
                        i += backslashes - 1;
                    }

                    hasToken = true;
                    continue;
                }

                current.Append('\\', backslashes);
                i += backslashes - 1;
                hasToken = true;
                continue;
            }

            if (c == '"')
            {
                inQuotes = !inQuotes;
                hasToken = true;
                continue;
            }

            if (char.IsWhiteSpace(c) && !inQuotes)
            {
                if (hasToken)
                {
                    result.Add(current.ToString());
                    current.Clear();
                    hasToken = false;
                }

                continue;
            }

            current.Append(c);
            hasToken = true;
        }

        if (hasToken)
        {
            result.Add(current.ToString());
        }

        return result;
    }
}
