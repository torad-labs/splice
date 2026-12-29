#!/usr/bin/perl
# Claude Desktop starts only stdio MCP servers, and starts each one twice. For a server the Splice daemon answers itself
# this carries the lines between the two in a few megabytes, where the Java bridge took about 180 for each. Any other
# server is the Java bridge's, and so is a machine that cannot run this: both go on as the bridge, before a line is read.
#
# The daemon answers such a server with one JSON body to each POST and sends nothing on its own (McpRoutes), so there is
# no stream to hold. Requests go side by side; initialize and notifications go in order, each before what follows it.
use strict;
use warnings;
use Errno qw(EAGAIN ECONNREFUSED EINPROGRESS EINTR EWOULDBLOCK);
use Fcntl qw(F_GETFL F_SETFL O_NONBLOCK);
use JSON::PP ();
use Socket qw(AF_INET INADDR_LOOPBACK SOCK_STREAM SOL_SOCKET SO_ERROR pack_sockaddr_in);
use Time::HiRes qw(time);

# A daemon that restarts is back within seconds, and a request it refused to connect for was never sent.
use constant CONNECT_FOR => 10;
use constant CONNECT_AGAIN => 0.25;
use constant PROBE_FOR => 5;
# Reading a call's long payload here would hold up every other call, so a longer line is read only where it names a
# method whose order counts.
use constant PARSED_BYTES => 65_536;
use constant ORDERED_METHOD => qr{"method"\s*:\s*"(?:initialize"|notifications/)};
use constant READ_BYTES => 65_536;
# select says a pipe takes at least this much without blocking.
use constant WRITE_BYTES => 4_096;
use constant NOT_JSON => -32_700;
use constant SERVER_ERROR => -32_000;

my ($port, $key_file, $name, @bridge) = @ARGV;
die "usage: desktop-mcp-relay PORT KEY_FILE NAME BRIDGE...\n" unless @bridge;
my $json = JSON::PP->new->utf8->allow_nonref->canonical->max_depth(100_000);
my $path = $name;
$path =~ s/([^A-Za-z0-9._~-])/sprintf '%%%02X', ord $1/ge;
my ($session, $version);

sub request {
    my ($method, $body) = @_;
    # Read for each request, so a key that was replaced is the one the next request carries.
    open my $file, '<:raw', $key_file or return;
    my $key = <$file>;
    close $file;
    return unless defined $key;
    $key =~ s/\s+\z//;
    my @head = ("$method /mcp/$path HTTP/1.1", "Host: 127.0.0.1:$port", "Authorization: Bearer $key",
        'X-Splice-Caller: desktop', 'Accept: application/json', 'Connection: close');
    push @head, "Mcp-Session-Id: $session" if defined $session;
    push @head, "MCP-Protocol-Version: $version" if defined $version;
    push @head, 'Content-Type: application/json', 'Content-Length: ' . length $body if defined $body;
    return join("\r\n", @head) . "\r\n\r\n" . ($body // '');
}

sub begin {
    my ($call) = @_;
    delete $call->{again};
    socket(my $fh, AF_INET, SOCK_STREAM, 0) or return fail($call, "$!");
    fcntl $fh, F_SETFL, fcntl($fh, F_GETFL, 0) | O_NONBLOCK;
    @$call{qw(fh sent in opened)} = ($fh, 0, '', 0);
    return if connect($fh, pack_sockaddr_in($port, INADDR_LOOPBACK)) || $! == EINPROGRESS;
    refused($call, $!);
}

sub refused {
    my ($call, $why) = @_;
    close delete $call->{fh};
    return fail($call, "$why") unless $why == ECONNREFUSED && time < $call->{until};
    $call->{again} = time + CONNECT_AGAIN;
}

sub fail { my ($call, $why) = @_; $call->{failed} = "Splice could not reach the MCP server '$name' ($why)"; }

sub send_some {
    my ($call) = @_;
    unless ($call->{opened}) {
        my $error = unpack 'i', getsockopt($call->{fh}, SOL_SOCKET, SO_ERROR);
        if ($error) { local $! = $error; return refused($call, $!); }
        $call->{opened} = 1;
    }
    my $n = syswrite $call->{fh}, $call->{out}, READ_BYTES, $call->{sent};
    if (defined $n) { $call->{sent} += $n }
    elsif (!($! == EAGAIN || $! == EWOULDBLOCK || $! == EINTR)) { broken($call, "$!") }
}

sub receive_some {
    my ($call) = @_;
    my $n = sysread $call->{fh}, $call->{in}, READ_BYTES, length $call->{in};
    if (!defined $n) { broken($call, "$!") unless $! == EAGAIN || $! == EWOULDBLOCK || $! == EINTR; return }
    answered($call, $n == 0);
}

sub broken { my ($call, $why) = @_; close delete $call->{fh}; fail($call, $why); }

# A chunked body put together, or nothing where a chunk, a line end or the last chunk is missing.
sub unchunked {
    my ($rest) = @_;
    my $body = '';
    while ($rest =~ s/\A([0-9A-Fa-f]+)[ \t]*(?:;[^\r\n]*)?\r\n//) {
        my $size = hex $1;
        if ($size == 0) { return $rest =~ /\A(?:[^\r\n]+\r\n)*\r\n\z/ ? $body : undef }
        return undef if length $rest < $size + 2 || substr($rest, $size, 2) ne "\r\n";
        $body .= substr $rest, 0, $size;
        substr($rest, 0, $size + 2) = '';
    }
    return undef;
}

# The answer once it is whole: its status, its headers by lower-case name, and its body.
sub answered {
    my ($call, $ended) = @_;
    unless ($call->{head}) {
        my $at = index $call->{in}, "\r\n\r\n";
        if ($at >= 0) {
            my ($first, @lines) = split /\r\n/, substr($call->{in}, 0, $at + 4, '');
            $call->{status} = $first =~ m{\AHTTP/1\.[01] (\d{3})} ? $1 : 0;
            $call->{head} = { map { /\A([^:]+):\s*(.*?)\s*\z/ ? (lc $1 => $2) : () } @lines };
        }
    }
    my $head = $call->{head};
    my $length = $head && $head->{'content-length'};
    my $whole = $head && defined $length ? length $call->{in} >= $length : $ended && $head;
    return unless $whole || $ended;
    close delete $call->{fh};
    my $chunked = $whole && lc($head->{'transfer-encoding'} // '') eq 'chunked';
    my $body = $chunked ? unchunked($call->{in}) : $call->{in};
    return fail($call, 'it closed the connection without a whole answer') unless $whole && defined $body;
    $call->{in} = $body;
    $call->{done} = 1;
}

# Whether the daemon answers the server itself: it has no stream of such a server to open, and says so.
sub answered_here {
    my $out = request('GET') // return 0;
    my $probe = { out => $out, until => 0 };
    begin($probe);
    my $until = time + PROBE_FOR;
    while (!$probe->{done} && !$probe->{failed}) {
        my $left = $until - time;
        return 0 if $left <= 0;
        my ($r, $w) = ('', '');
        vec($probe->{sent} < length $out ? $w : $r, fileno $probe->{fh}, 1) = 1;
        next unless select($r, $w, undef, $left) > 0;
        $probe->{sent} < length $out ? send_some($probe) : receive_some($probe);
    }
    return !$probe->{failed} && $probe->{status} == 405;
}

unless (eval { answered_here() }) {
    $ENV{SPLICE_MCP_BRIDGE} = 'java';
    exec { $bridge[0] } @bridge or die "desktop-mcp-relay: cannot start the bridge: $!\n";
}

my ($in, $out, $ended) = ('', '', 0);
my (@waiting, @calls, $ordered);

sub parsed { my ($line) = @_; my $message = eval { $json->decode($line) }; return ref $message eq 'HASH' ? $message : undef }

sub start {
    my ($line) = @_;
    my $message = length $line <= PARSED_BYTES || $line =~ ORDERED_METHOD ? parsed($line) : undef;
    my $call = { line => $line, message => $message, until => time + CONNECT_FOR };
    $ordered = $call if $message && !(defined $message->{method} && exists $message->{id}
        && $message->{method} ne 'initialize');
    push @calls, $call;
    my $sent = request('POST', $line);
    return fail($call, 'its access key could not be read') unless defined $sent;
    $call->{out} = $sent;
    begin($call);
}

sub finish {
    my ($call) = @_;
    $ordered = undef if $ordered && $ordered == $call;
    my $why = $call->{failed};
    if (!$why && ($call->{status} < 200 || $call->{status} > 299)) {
        $why = "the MCP server '$name' answered HTTP $call->{status}";
    }
    if (!$why && $call->{in} =~ /\S/) {
        # One message to a line: a line break in a JSON body is only ever space between its parts.
        $call->{in} =~ tr/\r\n/  /;
        $out .= "$call->{in}\n";
        my $message = $call->{message};
        return unless $message && ($message->{method} // '') eq 'initialize';
        $session = $call->{head}{'mcp-session-id'} // $session;
        my $answer = parsed($call->{in});
        my $result = $answer && $answer->{result};
        $version = $result->{protocolVersion} if ref $result eq 'HASH' && defined $result->{protocolVersion};
        return;
    }
    my $message = $call->{message} // parsed($call->{line});
    return error(undef, NOT_JSON, 'the line is not a JSON-RPC message') unless $message;
    my $asked = defined $message->{method} && exists $message->{id};
    return unless $why || $asked;
    $why //= "the MCP server '$name' took the request without answering it";
    print STDERR "splice desktop-mcp: $why\n";
    error($message->{id}, SERVER_ERROR, $why) if $asked;
}

sub error {
    my ($id, $code, $why) = @_;
    $out .= $json->encode({ jsonrpc => '2.0', id => $id, error => { code => $code, message => $why } }) . "\n";
}

binmode STDIN;
binmode STDOUT;
while (1) {
    start(shift @waiting) while @waiting && !$ordered;
    my @over = grep { $_->{done} || $_->{failed} } @calls;
    if (@over) {
        @calls = grep { !$_->{done} && !$_->{failed} } @calls;
        finish($_) for @over;
        next;
    }
    last if $ended && !@waiting && !@calls && $out eq '';
    my ($r, $w, $wait) = ('', '', undef);
    vec($r, fileno STDIN, 1) = 1 unless $ended;
    vec($w, fileno STDOUT, 1) = 1 if $out ne '';
    for my $call (@calls) {
        if ($call->{again}) {
            my $left = $call->{again} - time;
            $left = 0 if $left < 0;
            $wait = $left if !defined $wait || $left < $wait;
        } else {
            vec($call->{sent} < length $call->{out} ? $w : $r, fileno $call->{fh}, 1) = 1;
        }
    }
    my $ready = select $r, $w, undef, $wait;
    next if $ready < 0;
    if (vec $w, fileno STDOUT, 1) {
        my $n = syswrite STDOUT, $out, WRITE_BYTES;
        substr($out, 0, $n, '') if $n;
    }
    for my $call (@calls) {
        if ($call->{again}) { begin($call) if time >= $call->{again} }
        elsif (vec $w, fileno $call->{fh}, 1) { send_some($call) }
        elsif (vec $r, fileno $call->{fh}, 1) { receive_some($call) }
    }
    next if $ended || !vec $r, fileno STDIN, 1;
    my $n = sysread STDIN, $in, READ_BYTES, length $in;
    next unless defined $n;
    $ended = 1 if $n == 0;
    if ($n && index($in, "\n", length($in) - $n) >= 0) {
        my $end = rindex $in, "\n";
        push @waiting, grep { /\S/ } split /\n/, substr $in, 0, $end + 1, '';
    }
    push @waiting, $in if $ended && $in =~ /\S/;
}
