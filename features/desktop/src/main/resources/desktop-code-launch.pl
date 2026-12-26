#!/usr/bin/perl
use strict;
use warnings;
use JSON::PP qw(decode_json encode_json);

# The prefix belongs to the host (normally seatd-pipe); only change the native child's options.
my $catalog = shift @ARGV;
my @prefix;
push @prefix, shift @ARGV while @ARGV && $ARGV[0] ne '--';
die "desktop-code-launch: expected -- and a program\n" unless @ARGV >= 2;
shift @ARGV;
my $program = shift @ARGV;

sub read_object {
    my ($path) = @_;
    open my $file, '<:raw', $path or die "cannot read settings\n";
    local $/;
    my $value = decode_json(<$file>);
    return $value if ref($value) eq 'HASH';
    die "invalid settings object\n";
}

sub key_of {
    my ($id) = @_;
    $id =~ s/\[1m\]$//i;
    return lc $id;
}

sub caps_of {
    my ($settings) = @_;
    my %by_model;
    my $rows = $settings->{modelSettings} // {};
    for my $id (keys %$rows) {
        next unless ref($rows->{$id}) eq 'HASH' && defined $rows->{$id}{autoCompactWindow};
        my $key = key_of($id);
        $by_model{$key} = $rows->{$id}{autoCompactWindow} if $key eq $id || !exists $by_model{$key};
    }
    return { default => $settings->{autoCompactWindow}, models => \%by_model };
}

sub apply_windows {
    my $rows = read_object($catalog)->{modelSettings};
    return unless keys %$rows;
    my ($at, $attached, $sources);
    for (my $i = 0; $i < @ARGV && $ARGV[$i] ne '--'; ++$i) {
        if ($ARGV[$i] eq '--settings') { $at = ++$i; $attached = 0 }
        elsif ($ARGV[$i] =~ /^--settings=/) { $at = $i; $attached = 1 }
        elsif ($ARGV[$i] eq '--setting-sources') { $sources = $ARGV[++$i] }
        elsif ($ARGV[$i] =~ /^--setting-sources=(.*)$/) { $sources = $1 }
    }
    my $inline = {};
    if (defined $at) {
        my $raw = $ARGV[$at];
        $raw =~ s/^--settings=// if $attached;
        # Desktop supplies inline JSON. Never expand a caller-owned file (possibly secret) into argv.
        die "not inline settings\n" unless defined $raw && $raw =~ /^\s*\{/;
        $inline = decode_json($raw);
    }
    my %enabled = map { $_ => 1 } split /,/, ($sources // 'user,project,local');
    my $home = $ENV{CLAUDE_CONFIG_DIR} // "$ENV{HOME}/.claude";
    my @layers;
    for my $source (['user', "$home/settings.json"], ['project', '.claude/settings.json'],
                    ['local', '.claude/settings.local.json']) {
        next unless $enabled{$source->[0]} && -f $source->[1];
        my $layer = eval { read_object($source->[1]) };
        if ($layer) { push @layers, $layer }
        else { warn "Splice: skipped unreadable settings file $source->[1]\n" }
    }
    push @layers, $inline;
    @layers = map { caps_of($_) } @layers;
    my %caps;
    for my $id (keys %$rows) {
        my $limit = $rows->{$id}{autoCompactWindow};
        my $effective;
        my $key = key_of($id);
        for my $layer (@layers) {
            my $value = $layer->{models}{$key} // $layer->{default};
            $effective = $value if defined $value;
        }
        $caps{$id} = defined $effective && $effective =~ /^\d+$/ && $effective < $limit ? 0 + $effective : $limit;
    }
    for my $id (keys %caps) { $inline->{modelSettings}{$id}{autoCompactWindow} = $caps{$id} }
    my $json = encode_json($inline);
    if (defined $at) { $ARGV[$at] = $attached ? "--settings=$json" : $json }
    else { unshift @ARGV, '--settings', $json }
}

eval { apply_windows(); 1 } or warn "Splice: Code window caps not applied; launch settings could not be merged.\n";
my @command = (@prefix, $program, @ARGV);
exec { $command[0] } @command or die "desktop-code-launch: cannot execute program: $!\n";
