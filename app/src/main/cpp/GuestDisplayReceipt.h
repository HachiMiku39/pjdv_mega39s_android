#pragma once
#include <atomic>
#include <memory>

// Signalled after the Vulkan compositor fence, on a successful WSI present of this exact frame.
// The guest's VI worker is the sole owner of the decision to return its slot to the producer.
using GuestDisplayReceipt = std::shared_ptr<std::atomic<bool>>;
