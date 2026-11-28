param([uri] $Endpoint = 'ws://127.0.0.1:8080/ws')

$ErrorActionPreference = 'Stop'

function Send-Request($Socket, [string] $Type, $Payload) {
    $requestId = [guid]::NewGuid().ToString()
    $version = if ($Type -eq 'client_handshake') { 1 } else { 2 }
    $envelope = @{ version = $version; type = $Type; requestId = $requestId; payload = $Payload }
    $bytes = [Text.Encoding]::UTF8.GetBytes(($envelope | ConvertTo-Json -Compress -Depth 10))
    $deadline = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds(5))
    try {
        [void]($Socket.SendAsync([ArraySegment[byte]]::new($bytes),
            [Net.WebSockets.WebSocketMessageType]::Text, $true, $deadline.Token).GetAwaiter().GetResult())
    } finally {
        $deadline.Dispose()
    }
    return $requestId
}

function Read-Envelope($Socket) {
    $buffer = [byte[]]::new(4096)
    $data = [IO.MemoryStream]::new()
    $deadline = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds(5))
    try {
        do {
            $frame = $Socket.ReceiveAsync([ArraySegment[byte]]::new($buffer), $deadline.Token).GetAwaiter().GetResult()
            if ($frame.MessageType -ne [Net.WebSockets.WebSocketMessageType]::Text) {
                throw 'Expected a PairSync text message'
            }
            $data.Write($buffer, 0, $frame.Count)
            if ($data.Length -gt 262144) { throw 'PairSync message exceeded the demo limit' }
        } until ($frame.EndOfMessage)
        return ([Text.Encoding]::UTF8.GetString($data.ToArray()) | ConvertFrom-Json)
    } finally {
        $deadline.Dispose()
        $data.Dispose()
    }
}

function Read-Reply($Socket, [string] $Type, [string] $RequestId) {
    $reply = Read-Envelope $Socket
    if ($reply.type -ne $Type -or $reply.requestId -ne $RequestId) { throw "Expected a correlated $Type reply" }
    return $reply.payload
}

function Connect-Client([string] $Name) {
    $socket = [Net.WebSockets.ClientWebSocket]::new()
    $deadline = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds(5))
    try {
        [void]($socket.ConnectAsync($Endpoint, $deadline.Token).GetAwaiter().GetResult())
        $id = Send-Request $socket 'client_handshake' @{
            supportedVersions = @(2)
            identity = @{ id = [guid]::NewGuid().ToString(); displayName = $Name }
        }
        $hello = Read-Reply $socket 'server_handshake' $id
        if ($hello.selectedVersion -ne 2) { throw 'Expected PairSync protocol v2' }
        return $socket
    } catch {
        $socket.Dispose()
        throw
    } finally {
        $deadline.Dispose()
    }
}

function Confirm-Chat($Sender, $Recipient, [string] $SessionId, [string] $SenderId, [string] $Text) {
    $id = Send-Request $Sender 'chat_submit' @{ sessionId = $SessionId; text = $Text }
    foreach ($socket in @($Sender, $Recipient)) {
        $event = Read-Envelope $socket
        if ($event.type -ne 'chat_broadcast' -or $event.payload.sessionId -ne $SessionId -or
            $event.payload.message.senderId -ne $SenderId -or $event.payload.message.text -ne $Text) {
            throw 'Unexpected chat broadcast'
        }
    }
    [void](Read-Reply $Sender 'command_acknowledgement' $id)
}

$hostClient = $null
$guestClient = $null
try {
    $hostClient = Connect-Client 'Alex'
    $guestClient = Connect-Client 'Sam'
    $createId = Send-Request $hostClient 'create_session_request' @{
        project = @{ id = [guid]::NewGuid().ToString(); name = 'Local demo' }
    }
    $created = Read-Reply $hostClient 'create_session_response' $createId
    $sessionId = $created.session.id
    $joinId = Send-Request $guestClient 'join_session_request' @{
        sessionId = $sessionId
        invitationToken = $created.invitationToken
    }
    $joined = Read-Reply $guestClient 'join_session_response' $joinId
    $event = Read-Envelope $hostClient
    if ($event.type -ne 'participant_joined' -or $event.payload.participant.id -ne $joined.selfId) {
        throw 'Host did not receive the participant join'
    }
    Confirm-Chat $hostClient $guestClient $sessionId $created.selfId 'Hello from Alex'
    Confirm-Chat $guestClient $hostClient $sessionId $joined.selfId 'Hello from Sam'
    $leaveId = Send-Request $hostClient 'leave_session' @{ sessionId = $sessionId }
    [void](Read-Reply $hostClient 'command_acknowledgement' $leaveId)
    if ((Read-Envelope $guestClient).type -ne 'session_ended') { throw 'Guest did not receive session_ended' }
    Write-Host 'Two clients negotiated v2, joined one session, exchanged chat in both directions, and observed session end.'
} finally {
    if ($null -ne $guestClient) { $guestClient.Dispose() }
    if ($null -ne $hostClient) { $hostClient.Dispose() }
}
